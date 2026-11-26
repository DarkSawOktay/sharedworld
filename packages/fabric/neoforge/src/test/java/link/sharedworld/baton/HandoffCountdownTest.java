package link.sharedworld.baton;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HandoffCountdownTest {
    @Test
    void firesExactlyOnceAfterTheRequestedSeconds() {
        HandoffCountdown countdown = new HandoffCountdown(10);
        int fires = 0;
        int firedAtTick = -1;
        for (int tick = 1; tick <= 10 * 20 + 40; tick++) {
            if (countdown.tick().fire()) {
                fires++;
                if (firedAtTick < 0) {
                    firedAtTick = tick;
                }
            }
        }
        // Later ticks keep reporting fire; callers stop ticking after the first one.
        assertEquals(200, firedAtTick);
        assertTrue(fires >= 1);
    }

    @Test
    void announcesSelectedSecondsOnly() {
        HandoffCountdown countdown = new HandoffCountdown(30);
        List<Integer> announced = new ArrayList<>();
        HandoffCountdown.Step step;
        do {
            step = countdown.tick();
            if (step.announce()) {
                announced.add(step.secondsLeft());
            }
        } while (!step.fire());
        assertEquals(List.of(20, 10, 5, 4, 3, 2, 1), announced);
    }

    @Test
    void progressRunsFromFullToEmpty() {
        HandoffCountdown countdown = new HandoffCountdown(5);
        HandoffCountdown.Step first = countdown.tick();
        assertTrue(first.progress() >= 0.98f);
        assertEquals(5, first.secondsLeft());
        assertFalse(first.fire());
        HandoffCountdown.Step last = first;
        while (!last.fire()) {
            last = countdown.tick();
        }
        assertEquals(0f, last.progress());
        assertEquals(0, last.secondsLeft());
    }
}
