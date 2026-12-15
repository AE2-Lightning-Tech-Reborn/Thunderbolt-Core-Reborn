package com.moakiee.thunderbolt.core.crafting.algorithm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.JsonParser;
import com.moakiee.thunderbolt.core.crafting.algorithm.client.CraftingAlgorithmProviderScreen.LoopLayout;
import org.junit.jupiter.api.Test;

class AutoLoopDialogLayoutTest {
    @Test
    void wrappedWarningFitsAboveBothButtonsAndCompactModeFitsThePriorityRow() throws Exception {
        var style = JsonParser.parseString(Files.readString(Path.of(
                "src/main/resources/assets/ae2/screens/thunderbolt/crafting_algorithm_provider.json"))).getAsJsonObject();
        var widgets = style.getAsJsonObject("widgets");
        int buttonsTop = Math.min(widgets.getAsJsonObject("confirmAutoLoop").get("top").getAsInt(),
                widgets.getAsJsonObject("cancelAutoLoop").get("top").getAsInt());
        assertEquals(1f, LoopLayout.warningScale(5, 10));
        for (int lines : new int[] {3, 4, 5, 6, 8}) {
            float bottom = LoopLayout.WARNING_TOP + lines * 10 * LoopLayout.warningScale(lines, 10);
            assertTrue(bottom <= buttonsTop - 2, "overlap for " + lines + " lines");
        }
        int priorityTop = style.getAsJsonObject("text").getAsJsonObject("player_priority")
                .getAsJsonObject("position").get("top").getAsInt();
        assertTrue(priorityTop + 9 < LoopLayout.COMPACT_HEIGHT);
        assertTrue(LoopLayout.COMPACT_HEIGHT <= widgets.getAsJsonObject("autoLoop").get("top").getAsInt());
    }
}
