package local.tbprobe;

import static local.tbprobe.Probe.check;
import static local.tbprobe.Probe.proxy;

import java.util.List;
import java.util.Set;

import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.crafting.execution.CraftingSubmitResult;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuCluster;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuClusterProvider;

/** A routing sentinel. The real crafting service calls this pool, which never executes or extracts items. */
public final class MixedPool implements ExtendedCraftingCpuClusterProvider {
    public interface ForeignCpu extends ICraftingCPU {
        ICraftingSubmitResult claim(ICraftingPlan job);
    }

    enum Scenario {
        OFFLINE, FULL, TOO_SMALL, MANUAL_ONLY, LOW_PRIORITY, HIGH_PRIORITY, VANISHED,
        EXPLICIT_NATIVE, EXPLICIT_POOL, POOL_ONLY, POOL_FAILURE, EMPTY,
        NATIVE_ADDED, ADDED_EXPLICIT_NATIVE, ADDED_POOL_LOST, ADDED_NO_POOL, ADDED_SAFE,
        FOREIGN_HANDLED, FOREIGN_UNCLAIMED, FOREIGN_SAFE;

        boolean initiallyNative() {
            return switch (this) {
                case POOL_ONLY, POOL_FAILURE, EMPTY, NATIVE_ADDED, ADDED_EXPLICIT_NATIVE,
                        ADDED_POOL_LOST, ADDED_NO_POOL, ADDED_SAFE,
                        FOREIGN_HANDLED, FOREIGN_UNCLAIMED, FOREIGN_SAFE -> false;
                default -> true;
            };
        }

        boolean addNative() { return !initiallyNative() && this != EMPTY && this != POOL_ONLY && this != POOL_FAILURE; }
    }

    final Scenario scenario;
    boolean nativeVisible;
    private boolean online;
    private final ICraftingCPU child;
    private final ExtendedCraftingCpuCluster pool;
    final ICraftingLink link;
    ICraftingPlan submitted;
    ICraftingPlan offered;

    MixedPool(Scenario scenario) {
        this.scenario = scenario;
        nativeVisible = scenario.initiallyNative();
        online = scenario != Scenario.OFFLINE && scenario != Scenario.EMPTY && scenario != Scenario.ADDED_NO_POOL;
        child = proxy(ICraftingCPU.class, (p, m, a) -> switch (m.getName()) {
            case "isBusy" -> true;
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            case "toString" -> "Busy virtual CPU";
            default -> throw new UnsupportedOperationException(m.toString());
        });
        link = proxy(ICraftingLink.class, (p, m, a) -> {
            throw new UnsupportedOperationException("routing sentinel " + m);
        });
        pool = proxy(ExtendedCraftingCpuCluster.class, (p, m, a) -> switch (m.getName()) {
            case "prepareForCraftingService", "restoreCraftingLinks", "addWaitingKeys" -> null;
            case "getVisibleCpus", "getActiveCpus" -> scenario == Scenario.FULL ? List.of(child) : List.of();
            case "getAvailableStorage" -> switch (scenario) {
                case FULL -> 0L;
                case TOO_SMALL -> 1L;
                default -> 4096L;
            };
            case "isActive" -> online;
            case "isBusy" -> scenario == Scenario.FULL;
            case "canBeAutoSelectedFor" -> scenario != Scenario.MANUAL_ONLY;
            case "canHandle" -> true;
            case "isPreferredFor", "consumeCpuListChanged", "isFastPlanningEnabled" -> false;
            case "getCpuPriority" -> scenario == Scenario.HIGH_PRIORITY || scenario == Scenario.EXPLICIT_NATIVE ? 1 : -1;
            case "getCoProcessors" -> 4;
            case "tickCraftingLogic" -> Long.MIN_VALUE;
            case "getRequestedAmount", "insert" -> 0L;
            case "containsCpu" -> a[0] == p || a[0] == child;
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            case "toString" -> "test pool";
            case "submitJob" -> {
                check(submitted == null && online && scenario != Scenario.FULL && scenario != Scenario.TOO_SMALL,
                        "unexpected pool submission " + scenario);
                submitted = (ICraftingPlan) a[1];
                yield scenario == Scenario.POOL_FAILURE ? CraftingSubmitResult.CPU_BUSY
                        : CraftingSubmitResult.successful(link);
            }
            default -> throw new UnsupportedOperationException(m.toString());
        });
    }

    @Override public ExtendedCraftingCpuCluster getExtendedCraftingCpuCluster() { return pool; }

    void checkVisible(Set<? extends ICraftingCPU> cpus, ICraftingCPU nativeCpu) {
        check(cpus.size() == (nativeVisible ? 1 : 0) + (online ? 1 : 0) && cpus.contains(nativeCpu) == nativeVisible
                        && cpus.contains(scenario == Scenario.FULL ? child : pool) == online,
                "unexpected CPU list " + scenario + " " + cpus);
    }

    void afterPlanning() {
        if (scenario.addNative()) nativeVisible = true;
        if (scenario == Scenario.VANISHED || scenario == Scenario.ADDED_POOL_LOST || scenario == Scenario.ADDED_SAFE)
            online = false;
    }

    ICraftingCPU target(ICraftingCPU nativeCpu) {
        return switch (scenario) {
            case EXPLICIT_NATIVE, ADDED_EXPLICIT_NATIVE -> nativeCpu;
            case EXPLICIT_POOL -> pool;
            case FOREIGN_HANDLED, FOREIGN_UNCLAIMED, FOREIGN_SAFE -> proxy(ForeignCpu.class, (p, m, a) -> {
                check(m.getName().equals("claim") && offered == null, "unexpected foreign CPU callback " + m);
                offered = (ICraftingPlan) a[0];
                return scenario == Scenario.FOREIGN_HANDLED ? CraftingSubmitResult.successful(link) : null;
            });
            default -> null;
        };
    }
}
