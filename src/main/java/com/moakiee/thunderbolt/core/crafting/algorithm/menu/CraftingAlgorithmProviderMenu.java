package com.moakiee.thunderbolt.core.crafting.algorithm.menu;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;

import appeng.menu.AEBaseMenu;
import appeng.menu.ISubMenu;
import appeng.menu.implementations.MenuTypeBuilder;
import appeng.menu.guisync.ClientActionKey;
import net.minecraft.network.codec.ByteBufCodecs;

import com.moakiee.thunderbolt.ThunderboltCore;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltPlanningEngine;
import com.moakiee.thunderbolt.api.crafting.CraftingAlgorithmSelection;
import com.moakiee.thunderbolt.api.crafting.CraftingPlanningEngines;

/** Default server-authoritative submenu for a configurable algorithm provider. */
public final class CraftingAlgorithmProviderMenu extends AEBaseMenu implements ISubMenu {
    public static final MenuType<CraftingAlgorithmProviderMenu> TYPE = MenuTypeBuilder
            .create(CraftingAlgorithmProviderMenu::new, CraftingAlgorithmProviderMenuHost.class)
            .withMenuTitle(CraftingAlgorithmProviderMenuHost::getCraftingAlgorithmMenuTitle)
            .withInitialData(
                    CraftingAlgorithmProviderMenu::writeInitialData,
                    (host, menu, buf) -> menu.readInitialData(buf))
            .buildUnregistered(Identifier.fromNamespaceAndPath(
                    ThunderboltCore.MODID, "crafting_algorithm_provider"));

    public static final int PREVIOUS_ALGORITHM = 0;
    public static final int NEXT_ALGORITHM = 1;
    private static final int MAX_ALGORITHMS = 256;
    private static final ClientActionKey<Boolean> SMART_SEEDS = new ClientActionKey<>("smartSeeds");
    private static final ClientActionKey<Boolean> AUTO_LOOP = new ClientActionKey<>("autoLoop");
    private static final ClientActionKey<Integer> SEED_LIMIT = new ClientActionKey<>("seedLimit");

    private List<Identifier> algorithms;
    private final CraftingAlgorithmProviderMenuHost host;
    private int selectedIndex;
    private int priority;
    private int signedMultiplier;
    private boolean manualSeeds;

    public CraftingAlgorithmProviderMenu(
            int id, Inventory inventory, CraftingAlgorithmProviderMenuHost host) {
        super(TYPE, id, inventory, host);
        this.host = host;
        var current = host.snapshot();
        this.algorithms = selectableAlgorithms(host);
        this.selectedIndex = selectedIndex(algorithms, current.algorithmId(),
                host.getProvidedAlgorithm());
        this.priority = current.priority();
        if (host instanceof AutoLoopSettings.Host loops) {
            addDataSlot(new DataSlot() {
                @Override
                public int get() {
                    if (!isServerSide()) return signedMultiplier;
                    var settings = loops.autoLoopSettings();
                    return settings.enabled() ? settings.multiplier() : -settings.multiplier();
                }

                @Override
                public void set(int value) {
                    signedMultiplier = value;
                }
            });
            addDataSlot(new DataSlot() {
                @Override
                public int get() {
                    return (isServerSide() ? loops.autoLoopSettings().smart() : !manualSeeds) ? 0 : 1;
                }

                @Override
                public void set(int value) {
                    manualSeeds = value != 0;
                }
            });
            registerClientAction(SMART_SEEDS, ByteBufCodecs.BOOL, this::setSmartSeeds);
            registerClientAction(AUTO_LOOP, ByteBufCodecs.BOOL, this::setAutoLoop);
            registerClientAction(SEED_LIMIT, ByteBufCodecs.VAR_INT, this::setSeedLimit);
        }
        addDataSlot(new DataSlot() {
            @Override
            public int get() {
                return CraftingAlgorithmProviderMenu.this.selectedIndex;
            }

            @Override
            public void set(int value) {
                CraftingAlgorithmProviderMenu.this.selectedIndex = Math.floorMod(value, algorithms.size());
            }
        });
        addDataSlot(new DataSlot() {
            @Override
            public int get() {
                return CraftingAlgorithmProviderMenu.this.priority;
            }

            @Override
            public void set(int value) {
                CraftingAlgorithmProviderMenu.this.priority = value;
            }
        });
    }

    private static void writeInitialData(
            CraftingAlgorithmProviderMenuHost host, FriendlyByteBuf buf) {
        var current = host.snapshot();
        var algorithms = selectableAlgorithms(host);
        buf.writeVarInt(algorithms.size());
        algorithms.forEach(buf::writeIdentifier);
        buf.writeVarInt(selectedIndex(
                algorithms, current.algorithmId(), host.getProvidedAlgorithm()));
        buf.writeInt(current.priority());
    }

    private void readInitialData(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count <= 0 || count > MAX_ALGORITHMS) {
            throw new IllegalArgumentException("Invalid crafting algorithm count " + count);
        }
        var algorithms = new ArrayList<Identifier>(count);
        for (int i = 0; i < count; i++) {
            algorithms.add(buf.readIdentifier());
        }
        this.algorithms = List.copyOf(algorithms);
        selectedIndex = Math.floorMod(buf.readVarInt(), algorithms.size());
        priority = buf.readInt();
    }

    private static List<Identifier> selectableAlgorithms(
            CraftingAlgorithmProviderMenuHost host) {
        return CraftingPlanningEngines.selectableFor(host.getProvidedAlgorithms());
    }

    private static int selectedIndex(
            List<Identifier> algorithms,
            Identifier selected,
            Identifier provided) {
        int index = algorithms.indexOf(selected);
        if (index < 0) {
            index = algorithms.indexOf(provided);
        }
        return Math.max(index, 0);
    }

    @Override
    public boolean clickMenuButton(Player player, int id) {
        if (!stillValid(player)) {
            return false;
        }
        switch (id) {
            case PREVIOUS_ALGORITHM -> selectedIndex = Math.floorMod(selectedIndex - 1, algorithms.size());
            case NEXT_ALGORITHM -> selectedIndex = Math.floorMod(selectedIndex + 1, algorithms.size());
            default -> {
                return false;
            }
        }
        host.setSelection(new CraftingAlgorithmSelection(selectedAlgorithm(), priority));
        broadcastChanges();
        return true;
    }

    public boolean showAutoLoop() {
        return host instanceof AutoLoopSettings.Host
                && ThunderboltPlanningEngine.supportsAutoLoop(selectedAlgorithm());
    }

    public boolean autoLoopEnabled() {
        return signedMultiplier > 0;
    }

    public int seedLimit() {
        return signedMultiplier == 0 ? AutoLoopSettings.DEFAULT.multiplier() : Math.abs(signedMultiplier);
    }

    public boolean smartSeeds() {
        return !manualSeeds;
    }

    public void setSmartSeeds(Boolean smart) {
        if (smart == null || !showAutoLoop()) return;
        if (!isServerSide()) {
            sendClientAction(SMART_SEEDS, smart);
        } else if (stillValid(getPlayer()) && host instanceof AutoLoopSettings.Host loops) {
            var current = loops.autoLoopSettings();
            loops.setAutoLoopSettings(new AutoLoopSettings(current.enabled(), current.multiplier(), smart));
            broadcastChanges();
        }
    }

    public void setAutoLoop(Boolean enabled) {
        if (enabled == null || !showAutoLoop()) return;
        if (!isServerSide()) {
            sendClientAction(AUTO_LOOP, enabled);
        } else if (stillValid(getPlayer()) && host instanceof AutoLoopSettings.Host loops) {
            var current = loops.autoLoopSettings();
            loops.setAutoLoopSettings(new AutoLoopSettings(enabled, current.multiplier(), current.smart()));
            broadcastChanges();
        }
    }

    public void setSeedLimit(Integer limit) {
        if (limit == null || limit < 1 || limit > AutoLoopSettings.MAX || !showAutoLoop()) return;
        if (!isServerSide()) {
            sendClientAction(SEED_LIMIT, limit);
        } else if (stillValid(getPlayer()) && host instanceof AutoLoopSettings.Host loops) {
            var current = loops.autoLoopSettings();
            if (current.smart()) return;
            loops.setAutoLoopSettings(new AutoLoopSettings(current.enabled(), limit, false));
            broadcastChanges();
        }
    }

    public Identifier selectedAlgorithm() {
        return algorithms.get(selectedIndex);
    }

    public int priority() {
        return priority;
    }

    public Component selectedAlgorithmName() {
        return CraftingPlanningEngines.getName(selectedAlgorithm());
    }

    /** Author-declared baseline priority for the currently selected algorithm. */
    public int selectedAlgorithmPriority() {
        return CraftingPlanningEngines.algorithmPriority(selectedAlgorithm());
    }

    public boolean selectedAlgorithmIsKnown() {
        return CraftingPlanningEngines.isKnown(selectedAlgorithm());
    }

    public boolean selectedAlgorithmIsVanilla() {
        return CraftingPlanningEngines.VANILLA_ID.equals(selectedAlgorithm());
    }

    public boolean selectedAlgorithmIsPublic() {
        return CraftingPlanningEngines.isPublic(selectedAlgorithm());
    }

    @Override
    public CraftingAlgorithmProviderMenuHost getHost() {
        return host;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

}
