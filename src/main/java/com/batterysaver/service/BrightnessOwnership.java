package com.batterysaver.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ordered brightness-owner stack.
 *
 * Power Saver dimming and idle dimming can overlap (Power Saver 100->40, idle
 * 40->20). Releasing the lower layer must not write the display while the
 * upper layer is still active; releasing the top layer writes the value that
 * was current before that layer was applied (updated if lower layers were
 * released underneath it). A manual user change is detected by comparing the
 * current value with the releasing owner's own applied value — never by
 * numeric equality with some other owner's value.
 */
public final class BrightnessOwnership {
    private BrightnessOwnership() {}

    private static final class Entry {
        final String owner;
        final long id;
        final int applied;
        int previous; // restore target if this entry is released while on top

        Entry(String owner, long id, int applied, int previous) {
            this.owner = owner;
            this.id = id;
            this.applied = applied;
            this.previous = previous;
        }
    }

    /** Result of releasing a layer: whether to write {@code value} to the display. */
    public record Release(boolean write, int value) {}

    private static final List<Entry> STACK = new ArrayList<>();
    private static final AtomicLong NEXT_ID = new AtomicLong(1);

    /** Claims a brightness layer. Returns an opaque token for {@link #release(long)}. */
    public static synchronized long claim(String owner, int applied, int previous) {
        long id = NEXT_ID.getAndIncrement();
        if (applied >= 0 && applied <= 100) {
            STACK.add(new Entry(owner == null ? "unknown" : owner, id, applied, previous));
        }
        return id;
    }

    /**
     * Releases a layer.
     *
     * <p>If it was the top layer, the caller should write {@code value}
     * (the previous layer's applied value, or this layer's previous value when
     * the stack becomes empty). If it was not on top, the display must not be
     * touched; layers above it now restore to this layer's previous value.</p>
     */
    public static synchronized Release release(long token) {
        int idx = indexOf(token);
        if (idx < 0) return new Release(false, -1);
        boolean wasTop = idx == STACK.size() - 1;
        Entry removed = STACK.remove(idx);
        if (!wasTop) {
            for (int i = idx; i < STACK.size(); i++) {
                STACK.get(i).previous = removed.previous;
            }
            return new Release(false, -1);
        }
        return new Release(true, removed.previous);
    }

    /** Releases a layer without ever writing the display (manual-change path). */
    public static synchronized void releaseOnly(long token) {
        int idx = indexOf(token);
        if (idx < 0) return;
        boolean wasTop = idx == STACK.size() - 1;
        Entry removed = STACK.remove(idx);
        if (!wasTop) {
            for (int i = idx; i < STACK.size(); i++) {
                STACK.get(i).previous = removed.previous;
            }
        }
    }

    /** True when any live layer currently owns {@code value}. Retained for diagnostics/tests. */
    public static synchronized boolean isOwned(int value) {
        for (Entry e : STACK) if (e.applied == value) return true;
        return false;
    }

    private static int indexOf(long token) {
        for (int i = 0; i < STACK.size(); i++) if (STACK.get(i).id == token) return i;
        return -1;
    }

    /** Test hook. */
    static synchronized void reset() {
        STACK.clear();
    }
}
