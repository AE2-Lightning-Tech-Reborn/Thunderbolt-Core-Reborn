#!/usr/bin/env python3
"""Strict deterministic recipe projection for offline TB tests, with explicit exclusions."""

import argparse
import collections
import hashlib
import json
import pathlib
import struct


class Unsupported(ValueError):
    pass


def integer(value, default=1):
    if value is None:
        value = default
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not 0 < value <= (1 << 63) - 1
        or value != int(value)
    ):
        raise Unsupported("nonpositive, nonintegral or out-of-range quantity")
    return int(value)


def qty(node, default=1):
    if "count" in node and "amount" in node:
        raise Unsupported("ambiguous count and amount")
    return integer(node.get("count", node.get("amount")), default)


SHAPED = {
    "minecraft:crafting_shaped",
    "crafting_shaped",
    "extendedcrafting:shaped_table",
    "create:mechanical_crafting",
}
SHAPELESS = {"minecraft:crafting_shapeless", "crafting_shapeless"}
SINGLE_ITEM = {
    "mekanism:crushing",
    "mekanism:enriching",
    "minecraft:smelting",
    "smelting",
    "minecraft:blasting",
    "minecraft:smoking",
    "minecraft:campfire_cooking",
    "minecraft:stonecutting",
}
SINGLE_MEK = {
    "mekanism:chemical_conversion": ("item", "chemical"),
    "mekanism:oxidizing": ("item", "chemical"),
    "mekanism:activating": ("chemical", "chemical"),
    "mekanism:centrifuging": ("chemical", "chemical"),
    "mekanism:crystallizing": ("chemical", "item"),
    "mekanism:evaporating": ("fluid", "chemical"),
    "mekanism:pigment_extracting": ("item", "chemical"),
}
DOUBLE_MEK = {
    "mekanism:metallurgic_infusing": "item",
    "mekanism:nucleosynthesizing": "item",
    "mekanism:injecting": "item",
    "mekanism:purifying": "item",
    "mekanism:compressing": "item",
    "mekanism:painting": "item",
    "mekanism:dissolution": "chemical",
}
ORITECH = {
    "oritech:foundry",
    "oritech:grinder",
    "oritech:pulverizer",
    "oritech:assembler",
    "oritech:centrifuge",
    "oritech:centrifuge_fluid",
    "oritech:cooler",
    "oritech:refinery",
    "oritech:atomic_forge",
}
CREATE = {
    "create:mixing",
    "create:crushing",
    "create:cutting",
    "create:milling",
    "create:pressing",
    "create:compacting",
    "create:haunting",
    "create:filling",
    "create:emptying",
    "create:splashing",
}
META = {
    "type",
    "neoforge:conditions",
    "category",
    "group",
    "show_notification",
    "energy",
    "experience",
    "cookingtime",
    "time",
    "duration",
    "power_cost",
    "processing_time",
    "heat_requirement",
    "heatRequirement",
    "toast",
    "xp",
}
PREFIX = {"item": "item", "chemical": "chem", "fluid": "fluid"}


def merge(refs):
    counts = collections.Counter()
    for key, n in refs:
        counts[key] += n
    if any((n > (1 << 63) - 1 for n in counts.values())):
        raise Unsupported("merged amount overflow")
    # This stable order preserves physical outputs but cannot recover an encoded primary.
    return list(sorted(counts.items()))


class Converter:

    def __init__(self, item_tags, registry):
        self.tags = {
            "item": item_tags,
            "chemical": registry["chemical"],
            "fluid": registry["fluid"],
        }
        self.remainders = registry.get("item_remainders", {})
        self.materials = {k: set(v) for k, v in registry.get("materials", {}).items()}
        self.active = (
            set(registry["active_recipe_ids"])
            if "active_recipe_ids" in registry
            else None
        )
        self.virtual = {}
        self.rejected = []

    def validate_id(self, kind, name):
        if not isinstance(name, str) or ":" not in name or name.startswith("#"):
            raise Unsupported("invalid material id")
        if kind in self.materials and name not in self.materials[kind]:
            raise Unsupported("unregistered " + kind + " " + name)
        if name in ("minecraft:air", "minecraft:empty", "mekanism:empty"):
            raise Unsupported("empty material")
        return PREFIX[kind] + ":" + name

    def alternatives(self, node, kind):
        if isinstance(node, list):
            if not node:
                raise Unsupported("empty ingredient alternatives")
            refs = [self.alternatives(c, kind) for c in node]
            amounts = {n for _, n in refs}
            if len(amounts) != 1:
                raise Unsupported("alternative quantities differ")
            return (set().union(*(m for m, _ in refs)), amounts.pop())
        if isinstance(node, str):
            node = {"tag": node[1:]} if node.startswith("#") else {kind: node}
        if not isinstance(node, dict):
            raise Unsupported("unsupported ingredient shape")
        if any((k in node for k in ("components", "strict", "damage", "nbt"))):
            raise Unsupported("component or tool ingredient")
        n = qty(node)
        if node.get("type") == "draconicevolution:stack":
            if kind != "item" or set(node) - {"type", "items", "count"}:
                raise Unsupported("unsupported fusion catalyst")
            names = node.get("items")
            names = names if isinstance(names, list) else [names]
            return ({self.validate_id("item", v) for v in names}, n)
        if "ingredient" in node:
            if set(node) - {"ingredient", "count", "amount"}:
                raise Unsupported("unrecognized ingredient wrapper fields")
            keys, inner = self.alternatives(node["ingredient"], kind)
            return (keys, integer(n * inner))
        if node.get("type") in ("neoforge:compound", "forge:compound"):
            if set(node) - {"type", "children", "ingredients", "count", "amount"}:
                raise Unsupported("unrecognized compound fields")
            children = [node[k] for k in ("children", "ingredients") if k in node]
            if len(children) != 1:
                raise Unsupported("ambiguous compound children")
            keys, inner = self.alternatives(children[0], kind)
            return (keys, integer(n * inner))
        if "tag" in node:
            if set(node) - {"tag", "type", "count", "amount"}:
                raise Unsupported("unrecognized tag ingredient fields")
            name = node["tag"]
            if name not in self.tags[kind]:
                raise Unsupported("unresolved " + kind + " tag " + name)
            keys = {self.validate_id(kind, v) for v in self.tags[kind][name]}
            if not keys:
                raise Unsupported("empty " + kind + " tag " + name)
            return (keys, n)
        fields = {
            "item": "item",
            "items": "item",
            "chemical": "chemical",
            "gas": "chemical",
            "fluid": "fluid",
            "fluids": "fluid",
            "id": kind,
        }
        present = [k for k in fields if k in node]
        if len(present) != 1:
            raise Unsupported("unrecognized direct ingredient")
        field = present[0]
        if fields[field] != kind:
            raise Unsupported("ingredient kind mismatch")
        if set(node) - {field, "type", "count", "amount"}:
            raise Unsupported("unrecognized direct ingredient fields")
        name = node[field]
        if isinstance(name, list):
            keys = {self.validate_id(kind, v) for v in name}
        elif isinstance(name, str) and name.startswith("#"):
            keys, inner = self.alternatives({"tag": name[1:]}, kind)
        else:
            keys = {self.validate_id(kind, name)}
        return (keys, n)

    def ingredient(self, node, kind="item", default=1):
        if (
            isinstance(node, dict)
            and "count" not in node
            and ("amount" not in node)
            and (default != 1)
        ):
            node = dict(node, amount=default)
        keys, n = self.alternatives(node, kind)
        if len(keys) == 1:
            return (next(iter(keys)), n)
        digest = hashlib.sha256("\n".join(sorted(keys)).encode()).hexdigest()[:20]
        key = "tag_" + PREFIX[kind] + ":union/" + digest
        if key in self.virtual and self.virtual[key] != keys:
            raise AssertionError("union collision")
        self.virtual[key] = keys
        return (key, n)

    def output(self, node, kind="item", default=1):
        if isinstance(node, str):
            node = {"id": node}
        if not isinstance(node, dict):
            raise Unsupported("unsupported output shape")
        if "chance" in node and float(node["chance"]) != 1:
            raise Unsupported("probabilistic output")
        if set(node) - {
            "id",
            "item",
            "chemical",
            "fluid",
            "gas",
            "count",
            "amount",
            "chance",
        }:
            raise Unsupported("component or unrecognized output fields")
        fields = [k for k in ("id", "item", "chemical", "fluid", "gas") if k in node]
        if len(fields) != 1:
            raise Unsupported("ambiguous output material")
        actual = {
            "id": kind,
            "item": "item",
            "chemical": "chemical",
            "fluid": "fluid",
            "gas": "chemical",
        }[fields[0]]
        if actual != kind:
            raise Unsupported("output kind mismatch")
        return (self.validate_id(kind, node[fields[0]]), qty(node, default))

    def recipe(self, row, index):
        d = row["data"]
        t = d.get("type")
        ins = []
        outs = []
        used = set()
        crafting = False
        if self.active is not None and row["id"] not in self.active:
            raise Unsupported("not in runtime RecipeManager")

        def field(name, kind="item", default=1, optional=False):
            used.add(name)
            if name not in d:
                if optional:
                    return
                raise Unsupported("missing " + name)
            ins.append(self.ingredient(d[name], kind, default))

        def slots(name, kind="item"):
            used.add(name)
            if not isinstance(d.get(name), list):
                raise Unsupported("missing slot list " + name)
            ins.extend((self.ingredient(v, kind) for v in d[name]))

        def output(name, kind="item", optional=False, default=1):
            used.add(name)
            if name not in d:
                if optional:
                    return
                raise Unsupported("missing " + name)
            v = d[name]
            outs.extend(
                (
                    self.output(vv, kind, default)
                    for vv in (v if isinstance(v, list) else [v])
                )
            )

        for c in d.get("neoforge:conditions", []):
            if c.get("type") == "almostunified:conditional" and (
                not c.get("conditions_met", False)
            ):
                raise Unsupported("disabled runtime condition")
        if t in SHAPED:
            used |= {"key", "pattern"}
            crafting = True
            if not isinstance(d.get("pattern"), list) or not isinstance(
                d.get("key"), dict
            ):
                raise Unsupported("missing grid")
            counts = collections.Counter("".join(d["pattern"]))
            counts.pop(" ", None)
            if not counts:
                raise Unsupported("empty shaped pattern")
            for char, n in counts.items():
                if char not in d["key"]:
                    raise Unsupported("missing pattern key")
                key, amount = self.ingredient(d["key"][char])
                ins.append((key, integer(amount * n)))
            output("result")
        elif t in SHAPELESS:
            slots("ingredients")
            output("result")
            crafting = True
        elif t in SINGLE_ITEM:
            field("input" if t.startswith("mekanism:") else "ingredient")
            output("output" if t.startswith("mekanism:") else "result")
        elif t in SINGLE_MEK:
            a, b = SINGLE_MEK[t]
            field("input", a)
            output("output", b)
        elif t in DOUBLE_MEK:
            used.add("per_tick_usage")
            if d.get("per_tick_usage") is not False:
                raise Unsupported("per-tick chemical consumption")
            field("item_input")
            field("chemical_input", "chemical")
            output("output", DOUBLE_MEK[t])
        elif t in ("mekanism:chemical_infusing", "mekanism:pigment_mixing"):
            field("left_input", "chemical")
            field("right_input", "chemical")
            output("output", "chemical")
        elif t in ("mekanism:washing", "mekanism:chemical_washing"):
            field("chemical_input", "chemical")
            field("fluid_input", "fluid")
            output("output", "chemical")
        elif t == "mekanism:reaction":
            field("item_input")
            field("fluid_input", "fluid")
            field("chemical_input", "chemical")
            output("item_output", optional=True)
            output("chemical_output", "chemical", optional=True)
        elif t == "mekanism:separating":
            field("input", "fluid")
            output("left_chemical_output", "chemical")
            output("right_chemical_output", "chemical")
        elif t == "mekanism:rotary":
            allowed = META | {
                "chemical_input",
                "chemical_output",
                "fluid_input",
                "fluid_output",
            }
            if set(d) - allowed:
                raise Unsupported("unrecognized rotary fields")
            result = []
            for a, b, ak, bk in [
                ("chemical_input", "fluid_output", "chemical", "fluid"),
                ("fluid_input", "chemical_output", "fluid", "chemical"),
            ]:
                if a in d and b in d:
                    result.append(
                        {
                            "raw_index": index,
                            "id": row["id"] + "::" + ak + "_to_" + bk,
                            "type": t,
                            "inputs": [self.ingredient(d[a], ak)],
                            "outputs": [self.output(d[b], bk)],
                        }
                    )
                elif a in d or b in d:
                    raise Unsupported("unpaired rotary direction")
            if not result:
                raise Unsupported("empty rotary")
            return result
        elif t == "mekanism:combining":
            field("main_input")
            field("extra_input")
            output("output")
        elif t == "mekanism:sawing":
            field("input")
            output("main_output")
            used |= {"secondary_output", "secondary_chance"}
            if "secondary_output" in d:
                if d.get("secondary_chance") != 1:
                    raise Unsupported("probabilistic secondary output")
                output("secondary_output")
        elif t == "extendedcrafting:combination" or t == "mysticalagriculture:infusion":
            field("input")
            slots("ingredients")
            output("result")
        elif t in ORITECH:
            slots("ingredients")
            output("results")
            if "fluidInput" in d:
                field("fluidInput", "fluid", 1000)
            if "fluidOutput" in d:
                output("fluidOutput", "fluid", default=1000)
            if "fluidOutputs" in d:
                output("fluidOutputs", "fluid", default=1000)
        elif t == "create:sequenced_assembly":
            used |= {"ingredient", "transitional_item", "loops", "sequence", "results"}
            field("ingredient")
            transition = self.output(d.get("transitional_item"))
            if transition[1] != 1:
                raise Unsupported("nonunit transition")
            loops = integer(d.get("loops"))
            sequence = d.get("sequence")
            if not isinstance(sequence, list) or not sequence:
                raise Unsupported("empty assembly sequence")
            for step in sequence:
                if (
                    set(step) - {"type", "ingredients", "results"}
                    or step.get("type") != "create:deploying"
                ):
                    raise Unsupported("unsupported assembly step")
                ingredients = step.get("ingredients", [])
                results = step.get("results", [])
                if (
                    len(ingredients) != 2
                    or len(results) != 1
                    or self.ingredient(ingredients[0]) != transition
                    or (self.output(results[0]) != transition)
                ):
                    raise Unsupported("unsupported assembly transition")
                key, n = self.ingredient(ingredients[1])
                ins.append((key, integer(n * loops)))
            if not isinstance(d.get("results"), list) or len(d["results"]) != 1:
                raise Unsupported("weighted assembly results")
            output("results")
        elif t == "draconicevolution:fusion_crafting":
            used |= {"catalyst", "ingredients", "techLevel", "totalEnergy"}
            field("catalyst")
            for slot in d.get("ingredients", []):
                if (
                    set(slot) != {"consume", "ingredient"}
                    or slot["consume"] is not True
                ):
                    raise Unsupported("reusable fusion ingredient")
                ref = self.ingredient(slot["ingredient"])
                if ref[1] != 1:
                    raise Unsupported("sized fusion pedestal ingredient")
                ins.append(ref)
            output("result")
            crafting = True
        elif t in CREATE:
            used.add("ingredients")
            if not isinstance(d.get("ingredients"), list):
                raise Unsupported("missing create ingredients")
            for v in d["ingredients"]:
                kind = (
                    "fluid"
                    if isinstance(v, dict)
                    and ("amount" in v or "fluid" in v or "fluids" in v)
                    else "item"
                )
                ins.append(self.ingredient(v, kind))
            used.add("results")
            for v in d.get("results", []):
                outs.append(self.output(v, "fluid" if "amount" in v else "item"))
        elif t in ("enderio:alloy_smelting", "enderio:slicing"):
            slots("inputs")
            output("output")
        elif t == "actuallyadditions:empowering":
            field("base")
            slots("modifiers")
            output("result")
            used.add("color")
        elif t == "anvilcraft:unpack":
            slots("ingredients")
            output("results")
        elif t == "extendedae:crystal_assembler":
            slots("input_items")
            output("output")
            if "input_fluid" in d:
                field("input_fluid", "fluid")
        elif t == "immersiveengineering:crusher":
            field("input")
            output("result")
        else:
            raise Unsupported("recipe type")
        extra = set(d) - META - used
        if extra:
            raise Unsupported("unrecognized recipe fields " + ",".join(sorted(extra)))
        if not ins or not outs:
            raise Unsupported("empty input or output")
        if crafting:
            for key, n in list(ins):
                if key.startswith("item:"):
                    rem = self.remainders.get(key[5:])
                    if rem:
                        outs.append((self.validate_id("item", rem), n))
                elif any((k[5:] in self.remainders for k in self.virtual[key])):
                    raise Unsupported("remainder depends on alternative member")
        return [
            {
                "raw_index": index,
                "id": row["id"],
                "type": t,
                "inputs": merge(ins),
                "outputs": merge(outs),
            }
        ]

    def convert(self, rows):
        recipes = []
        for i, row in enumerate(rows):
            try:
                recipes.extend(self.recipe(row, i))
            except Unsupported as e:
                self.rejected.append(
                    {
                        "raw_index": i,
                        "id": row["id"],
                        "type": row["data"].get("type"),
                        "reason": str(e),
                    }
                )
        return recipes

    def closure(self, recipes, targets, boundaries=()):
        producers = collections.defaultdict(list)
        for i, r in enumerate(recipes):
            for key, _ in r["outputs"]:
                producers[key].append(i)
        seen = set()
        picked = set()
        todo = collections.deque(targets)
        boundaries = set(boundaries)
        while todo:
            key = todo.popleft()
            if key in seen:
                continue
            seen.add(key)
            if key in boundaries:
                continue
            if key in self.virtual:
                todo.extend(sorted(self.virtual[key]))
                continue
            for ri in producers.get(key, []):
                if ri in picked:
                    continue
                picked.add(ri)
                todo.extend((k for k, _ in recipes[ri]["inputs"]))
        physical = [recipes[i] for i in sorted(picked)]
        virtuals = sorted((k for k in seen if k in self.virtual))
        tags = [
            {
                "id": tag + "::" + k,
                "type": "tag_conversion",
                "raw_index": None,
                "inputs": [(k, 1)],
                "outputs": [(tag, 1)],
            }
            for tag in virtuals
            for k in sorted(self.virtual[tag])
        ]
        return physical + tags


def write_graph(path, recipes):
    materials = {k for r in recipes for f in ("inputs", "outputs") for k, _ in r[f]}
    real = sorted((k for k in materials if not k.startswith("tag_")))
    virtual = sorted(materials - set(real))
    keys = real + virtual
    mid = {k: i for i, k in enumerate(keys)}
    with path.open("wb") as f:
        f.write(struct.pack(">iiiii", -0x415752, 2, len(real), len(keys), len(recipes)))
        for r in recipes:
            outs = r["outputs"]
            key, n = outs[0]
            extra = outs[1:]
            f.write(
                struct.pack(
                    ">iqii",
                    mid[key],
                    n,
                    0 if r["type"] == "tag_conversion" else 1,
                    len(extra),
                )
            )
            for k, a in extra:
                f.write(struct.pack(">iq", mid[k], a))
            f.write(struct.pack(">i", len(r["inputs"])))
            for k, a in r["inputs"]:
                f.write(struct.pack(">iq", mid[k], a))
    return ({k: i + 1 for k, i in mid.items()}, len(real))


def _put_varint(buf, value):
    if value < 0:
        raise ValueError("negative varint")
    while True:
        chunk = value & 0x7F
        value >>= 7
        if value:
            buf.append(chunk | 0x80)
        else:
            buf.append(chunk)
            return


def _format_display_name(key):
    if key.startswith("tag_"):
        return key
    kind, rest = key.split(":", 1)
    if ":" in rest:
        namespace, path = rest.split(":", 1)
    else:
        namespace, path = "", rest
    title = path.replace("/", " ").replace("_", " ").title()
    if kind == "fluid":
        return f"Fluid: {title} ({namespace})" if namespace else f"Fluid: {title}"
    if kind == "chem":
        return f"Chemical: {title} ({namespace})" if namespace else f"Chemical: {title}"
    return f"{title} ({namespace})" if namespace else title


def write_awr_v3(prefix, recipes, virtual_tags):
    """Write a full deterministic AWR v3 graph (<prefix>.awr and <prefix>.names.tsv)."""
    prefix = pathlib.Path(prefix)
    prefix.parent.mkdir(parents=True, exist_ok=True)
    used_tags = sorted(
        {
            k
            for r in recipes
            for k, _ in r["inputs"]
            if k.startswith("tag_") and k in virtual_tags
        }
    )
    tag_recipes = [
        {
            "id": tag + "::" + member,
            "type": "tag_conversion",
            "raw_index": None,
            "inputs": [(member, 1)],
            "outputs": [(tag, 1)],
        }
        for tag in used_tags
        for member in sorted(virtual_tags[tag])
    ]
    all_recipes = list(recipes) + tag_recipes
    materials = {k for r in all_recipes for f in ("inputs", "outputs") for k, _ in r[f]}
    real = sorted((k for k in materials if not k.startswith("tag_")))
    virtual = sorted((k for k in materials if k.startswith("tag_")))
    keys = real + virtual
    handles = {k: i + 1 for i, k in enumerate(keys)}
    n_real = len(real)

    groups = collections.defaultdict(list)
    for r in all_recipes:
        anchor_key, anchor_amt = r["outputs"][0]
        anchor_handle = handles[anchor_key]
        is_tag = r["type"] == "tag_conversion"
        byproducts = [(handles[k], amt) for k, amt in r["outputs"][1:]]
        inputs = [(handles[k], amt) for k, amt in r["inputs"]]
        groups[anchor_handle].append(
            (0 if is_tag else 1, anchor_amt, is_tag, sorted(byproducts), sorted(inputs))
        )

    data = bytearray(b"AWR\x03")
    _put_varint(data, n_real)
    _put_varint(data, len(groups))
    prev_out = 0
    for out_handle in sorted(groups):
        _put_varint(data, out_handle - prev_out)
        prev_out = out_handle
        entries = groups[out_handle]
        _put_varint(data, len(entries))
        for cost, out_amt, is_tag, byproducts, inputs in entries:
            _put_varint(data, cost)
            _put_varint(data, out_amt)
            if is_tag:
                _put_varint(data, 0)
            else:
                _put_varint(data, 1)
                _put_varint(data, 1)
            _put_varint(data, len(byproducts))
            prev_by = 0
            for handle, amt in byproducts:
                _put_varint(data, amt)
                _put_varint(data, handle - prev_by)
                prev_by = handle
            _put_varint(data, len(inputs))
            prev_in = 0
            for handle, amt in inputs:
                _put_varint(data, amt)
                _put_varint(data, handle - prev_in)
                prev_in = handle

    awr_path = prefix.with_suffix(".awr")
    names_path = prefix.with_suffix(".names.tsv")
    awr_path.write_bytes(bytes(data))
    with names_path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("# handle\tresource\tname_en_us\tname_zh_cn\n")
        for key in real:
            label = _format_display_name(key)
            f.write(f"{handles[key]}\t{key}\t{label}\t{label}\n")
    return {
        "awr": str(awr_path),
        "names": str(names_path),
        "awr_sha256": hashlib.sha256(bytes(data)).hexdigest(),
        "n_real": n_real,
        "n_item": len(keys),
        "n_physical": len(recipes),
        "n_tag_edges": len(tag_recipes),
    }


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--source", type=pathlib.Path, required=True)
    p.add_argument("--out", type=pathlib.Path)
    p.add_argument("--awr-out", type=pathlib.Path)
    p.add_argument("--target", default="item:mekanism_extras:infinite_control_circuit")
    a = p.parse_args()
    if a.out is None and a.awr_out is None:
        p.error("at least one of --out or --awr-out is required")
    rows = json.loads((a.source / "tb-recipe-export.json").read_text(encoding="utf-8"))
    tags = json.loads((a.source / "tb-tag-members.json").read_text(encoding="utf-8"))
    reg = json.loads((a.source / "tb-registry-tags.json").read_text(encoding="utf-8"))
    if tags["errors"] or reg["errors"]:
        raise ValueError("registry export errors")
    c = Converter(tags["members"], reg)
    candidates = c.convert(rows)
    if a.awr_out is not None:
        awr_info = write_awr_v3(a.awr_out, candidates, c.virtual)
        print(json.dumps(awr_info, indent=2))
    if a.out is not None:
        selected = c.closure(candidates, [a.target])
        a.out.mkdir(exist_ok=True, parents=True)
        ids, nreal = write_graph(a.out / "graph.bin", selected)
        meta = {
            "target": a.target,
            "materials": ids,
            "n_real": nreal,
            "recipes": selected,
            "counts": {
                "raw": len(rows),
                "accepted": len(candidates),
                "selected_physical": sum((r["type"] != "tag_conversion" for r in selected)),
                "tag_edges": sum((r["type"] == "tag_conversion" for r in selected)),
                "real_materials": nreal,
                "total_materials": len(ids),
            },
            "source_sha256": {
                p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                for p in a.source.glob("tb-*.json")
            },
            "graph_sha256": hashlib.sha256((a.out / "graph.bin").read_bytes()).hexdigest(),
            "rejections": c.rejected,
        }
        (a.out / "model.json").write_text(
            json.dumps(meta, indent=2, ensure_ascii=False) + "\n"
        )
        print(json.dumps(meta["counts"], indent=2))
        print(
            "rejections",
            collections.Counter((r["reason"] for r in c.rejected)).most_common(25),
        )
        print("target", ids[a.target])


if __name__ == "__main__":
    main()
