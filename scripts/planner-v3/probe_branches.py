"""Replay the first WIDEN choice with each eligible route first, in a temporary JVM."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
PACKAGE = "com.moakiee.thunderbolt.core.crafting.planner"
FRONTIER = HERE.parents[1] / "src/main/java" / PACKAGE.replace(".", "/") / "V3DeepFrontier.java"

# This is a single-threaded counterfactual probe. Never add a training switch to the live search.
CHOICE = """
        if (offered.isEmpty() && keep > 1) {
            choices = Math.min(keep, BRANCH_LIMIT);
            var chosen = scored.get(branch);
            var pattern = chosen.route();
            long count = Sat.ceilDiv(needHint, pattern.outputAmount());
            double pressure = 0, ready = 0, alternatives = 0, solved = 0, raw = 0;
            for (var slot : pattern.inputs()) {
                long stock = graph.ordinaryStock(slot.key());
                long need = Sat.mul(count, slot.amount());
                if (stock >= need) ready++;
                int producers = graph.patternsFor(slot.key()).size();
                alternatives += producers;
                if (producers == 0) raw++;
                if (solvedRank.containsKey(slot.key())) solved++;
                pressure = Math.max(pressure, (double) need / (1.0 + stock));
            }
            StringBuilder data = new StringBuilder();
            for (double d : new double[]{branch, scored.size(), needHint, count, pattern.outputAmount(),
                    pattern.inputs().size(), pattern.byproducts().size(), pattern.executionCost(),
                    chosen.tier().ordinal(), chosen.p1(), chosen.p2(), chosen.p3(),
                    onStack.size(), pressure, ready, solved, alternatives, raw, graph.ordinaryStock(key),
                    key.equals(target) ? 1 : 0, mode.ordinal()}) {
                if (!data.isEmpty()) data.append(' ');
                data.append(d);
            }
            offered = data.toString();
            if (branch > 0) scored.add(0, scored.remove(branch));
        }
"""


def replace_once(source, anchor, replacement):
    if source.count(anchor) != 1:
        raise ValueError(f"review changed branch probe location: {anchor}")
    return source.replace(anchor, replacement)


def instrument(tmp, limit):
    if limit < 2:
        raise ValueError("at least two alternatives required")
    code = FRONTIER.read_text(encoding="utf-8")
    code = replace_once(code, "    private enum Tier", """    static int branch, choices;
    static String offered;
    private enum Tier""")
    anchor = "        int keep = Math.min(candLimit, scored.size());"
    code = replace_once(code, anchor, anchor + CHOICE.replace("BRANCH_LIMIT", str(limit)))
    (tmp / FRONTIER.name).write_text(code, encoding="utf-8")
    probe = HERE / "ComponentProbe.java"
    code = replace_once(probe.read_text(encoding="utf-8"), 'batch_fraction"', 'batch_fraction,choices,branch,features"')
    anchor = "for (int allocation : budgets) {"
    code = replace_once(code, anchor, anchor + """
                        V3DeepFrontier.choices = 1;
                        for (int pick = 0; pick < V3DeepFrontier.choices; pick++) {
                            V3DeepFrontier.branch = pick;
                            V3DeepFrontier.offered = "";""")
    code = replace_once(code, "csv(graphGroup), extra);",
                        'csv(graphGroup), extra + "," + V3DeepFrontier.choices + "," + pick + ","'
                        ' + V3DeepFrontier.offered);\n                        }')
    (tmp / probe.name).write_text(code, encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("classpath", type=Path, help="classpath.txt from a matching V3 AwrBench run")
    parser.add_argument("configs", nargs="+", type=Path, help="ordinary AwrBench configs")
    parser.add_argument("--limit", type=int, default=4, help="number of candidate leaders per choice")
    parser.add_argument("--budgets", default="16384,65536")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        instrument(tmp, args.limit)
        cp = args.classpath.read_text(encoding="utf-8").strip()
        subprocess.run(["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8",
                        "-cp", cp, "-d", directory, *sorted(tmp.glob("*.java"))], check=True)
        subprocess.run(["java", "-Xss16m", "-Xmx4g", "-XX:ActiveProcessorCount=2",
                        "-Dthunderbolt.maxReachablePlanningWork=65536", "-Dthunderbolt.maxCraftSearchWork=262144",
                        "-Dbench.methods=WIDEN", "-Dbench.scanWork=65536", "-Dbench.entryFeatures=true",
                        "-Dbench.seconds=30", "-Dbench.budgets=" + args.budgets, "-cp", directory + os.pathsep + cp,
                        PACKAGE + ".ComponentProbe", *args.configs], check=True)


if __name__ == "__main__":
    main()
