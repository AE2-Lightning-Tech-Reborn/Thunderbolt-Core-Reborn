package com.moakiee.thunderbolt.core.crafting.planner;

import java.io.IOException;
import java.util.Properties;

/** Auditable offline priors. Missing observations fall back to equal weights. */
final class V3SolverProfile {
    private static final Properties PRIORS = read();

    record Features(String family, int patterns, int variables, int rows) {
        String coarseGroup() { return family + "." + (patterns <= 16 ? "small" : patterns <= 64 ? "medium" : "wide"); }
        String group() { return coarseGroup() + (rows >= variables ? ".tall" : ".wide"); }
    }

    static Features features(long[] root, int width, int patterns, V3IntegerDictionary.Mode mode) {
        String family = mode.name();
        if (mode == V3IntegerDictionary.Mode.COST) {
            family = width - 2 > patterns ? "JOINT_COST" : "ORDINARY_COST";
            if (width - 2 == patterns) {
                for (int j = 1; j < width - 1; j++) {
                    if (root[j] <= patterns && root[width + j] == 0) { family = "TAG_COST"; break; }
                }
            }
        }
        return new Features(family, patterns, width - 2, root.length / width - 2);
    }

    static double weight(Features features, String strategy, int work, boolean incumbent) {
        if (Boolean.getBoolean("thunderbolt.plannerV3.neutralPriors")) return 1;
        int bin = work < 1_024 ? 0 : work < 4_096 ? 1 : work < 16_384 ? 2 : work < 65_536 ? 3 : 4;
        String suffix = "." + strategy + "." + (incumbent ? "optimal" : "feasible") + "." + bin;
        String value = PRIORS.getProperty(features.group() + suffix,
                PRIORS.getProperty(features.coarseGroup() + suffix,
                        PRIORS.getProperty(features.family() + suffix, "1")));
        try {
            double weight = Double.parseDouble(value);
            return Double.isFinite(weight) && weight > 0 ? Java17Compat.clamp(weight, 0.25, 4) : 1;
        } catch (NumberFormatException invalid) {
            return 1;
        }
    }

    private static Properties read() {
        var result = new Properties();
        try (var source = V3SolverProfile.class.getResourceAsStream("/planner-v3-solver-profile.properties")) {
            if (source != null) result.load(source);
        } catch (IOException | IllegalArgumentException invalid) {
            result.clear();
        }
        return result;
    }
}
