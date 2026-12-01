package io.github.vitorcamillo.wolfgames;

import org.junit.Test;
import static org.junit.Assert.*;

public class GamesActivityStateTest {
    @Test public void onStartKeepsFallbackStatusAfterReturningToTheApp() {
        assertFalse(GamesActivity.shouldHideStatusOnStart(true));
        assertTrue(GamesActivity.shouldHideStatusOnStart(false));
    }

    @Test public void pcChoiceVisibleWithSinglePc() {
        assertTrue(GamesActivity.shouldShowPcChoice(1));
        assertTrue(GamesActivity.shouldShowPcChoice(2));
        assertFalse(GamesActivity.shouldShowPcChoice(0));
    }

    @Test public void pairingButtonLabelReflectsProvisionedState() {
        assertEquals("Parear com o PC", GamesActivity.pairingButtonLabel(false));
        assertEquals("Parear de novo", GamesActivity.pairingButtonLabel(true));
    }

    @Test public void pairingCancellationIsPerAttempt() {
        GamesActivity.PairingAttempt first = new GamesActivity.PairingAttempt();
        first.cancel();
        GamesActivity.PairingAttempt second = new GamesActivity.PairingAttempt();
        assertTrue(first.isCancelled());
        assertFalse(second.isCancelled());
    }
}
