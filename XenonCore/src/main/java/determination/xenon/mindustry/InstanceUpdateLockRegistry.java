/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.mindustry;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/// Process-wide lock registry that prevents launching or concurrently modifying
/// a Mindustry instance while an in-place game version update or branch switch
/// is in progress.
@NotNullByDefault
public final class InstanceUpdateLockRegistry {

    private static final class LockEntry {
        final String reason;

        LockEntry(String reason) {
            this.reason = reason;
        }
    }

    private static final ConcurrentHashMap<String, LockEntry> ACTIVE_LOCKS = new ConcurrentHashMap<>();

    /// Handle releasing a held instance lock (idempotent on repeated `close()`).
    public interface LockHandle extends AutoCloseable {
        @Override
        void close();

        /// Returns `true` if this handle is still the active lock owner for `instanceId`.
        boolean owns(String instanceId);
    }

    private InstanceUpdateLockRegistry() {}

    /// Attempts to lock `instanceId` for `reason`.
    ///
    /// @return a {@link LockHandle} if acquired, or `null` if `instanceId` is already locked
    public static @Nullable LockHandle tryLock(String instanceId, String reason) {
        Objects.requireNonNull(instanceId, "instanceId");
        String normalizedReason = reason == null || reason.isBlank() ? "updating" : reason;
        LockEntry entry = new LockEntry(normalizedReason);
        if (ACTIVE_LOCKS.putIfAbsent(instanceId, entry) != null) {
            return null;
        }
        AtomicBoolean released = new AtomicBoolean(false);
        return new LockHandle() {
            @Override
            public void close() {
                if (released.compareAndSet(false, true)) {
                    ACTIVE_LOCKS.remove(instanceId, entry);
                }
            }

            @Override
            public boolean owns(String targetId) {
                return !released.get() && instanceId.equals(targetId) && ACTIVE_LOCKS.get(targetId) == entry;
            }
        };
    }

    /// Returns `true` if `instanceId` currently has an active in-place update lock.
    public static boolean isLocked(@Nullable String instanceId) {
        return instanceId != null && ACTIVE_LOCKS.containsKey(instanceId);
    }

    /// Returns the lock reason for `instanceId`, or `null` if unlocked.
    public static @Nullable String lockReason(@Nullable String instanceId) {
        if (instanceId == null) {
            return null;
        }
        LockEntry entry = ACTIVE_LOCKS.get(instanceId);
        return entry == null ? null : entry.reason;
    }
}
