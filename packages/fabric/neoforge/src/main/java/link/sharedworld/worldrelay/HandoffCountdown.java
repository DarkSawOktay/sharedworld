package link.sharedworld.worldrelay;

import java.util.Set;

/**
 * Tick arithmetic of a planned handoff, free of Minecraft types so it can be
 * unit-tested. One instance per countdown; {@link #tick()} is called once per
 * server tick (20 per second).
 */
public final class HandoffCountdown {
    public static final int TICKS_PER_SECOND = 20;
    public static final int DEFAULT_SECONDS = 30;
    public static final int MIN_SECONDS = 5;
    public static final int MAX_SECONDS = 300;
    private static final Set<Integer> ANNOUNCED_SECONDS = Set.of(60, 30, 20, 10, 5, 4, 3, 2, 1);

    /**
     * @param secondsLeft whole seconds still to wait (rounded up)
     * @param progress    bar fill from 1 (just started) to 0 (firing)
     * @param announce    true on the ticks where a chat reminder is due
     * @param fire        true from the last tick on; the caller stops ticking after the first one
     */
    public record Step(int secondsLeft, float progress, boolean announce, boolean fire) {
    }

    private final int totalTicks;
    private int remainingTicks;

    public HandoffCountdown(int seconds) {
        this.totalTicks = Math.max(1, seconds) * TICKS_PER_SECOND;
        this.remainingTicks = this.totalTicks;
    }

    public Step tick() {
        if (this.remainingTicks > 0) {
            this.remainingTicks--;
        }
        int secondsLeft = (this.remainingTicks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND;
        boolean fire = this.remainingTicks == 0;
        boolean announce = !fire
                && this.remainingTicks % TICKS_PER_SECOND == 0
                && ANNOUNCED_SECONDS.contains(secondsLeft);
        return new Step(secondsLeft, (float) this.remainingTicks / this.totalTicks, announce, fire);
    }

    public int secondsLeft() {
        return (this.remainingTicks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND;
    }
}
