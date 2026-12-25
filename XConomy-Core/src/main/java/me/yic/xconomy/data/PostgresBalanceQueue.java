package me.yic.xconomy.data;

import me.yic.xconomy.data.caches.Cache;
import me.yic.xconomy.data.syncdata.PlayerData;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Keep PostgreSQL writes in submission order, including SET and both legs of a transfer.
 * Only admission and cache bookkeeping use the monitor. Never hold it during JDBC calls.
 */
public final class PostgresBalanceQueue {
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4096), runnable -> {
                Thread thread = new Thread(runnable, "XConomy-PostgreSQL");
                thread.setDaemon(true);
                return thread;
            });
    private final Map<UUID, Integer> confirmedWrites = new HashMap<>();
    private final Map<UUID, CachedWrites> cachedWrites = new HashMap<>();
    private final Consumer<String> warning;
    private int pending;
    private int batches;

    private static final class CachedWrites {
        final PlayerData owner;
        int count;

        CachedWrites(PlayerData owner) {
            this.owner = owner;
        }
    }

    PostgresBalanceQueue(Consumer<String> warning) {
        this.warning = warning;
    }

    // Commands need the actual commit result. Do not allow a synchronous plugin to
    // spend a stale balance while a command is changing the same account.
    public synchronized <T> CompletableFuture<T> submit(Supplier<T> action, UUID... accounts) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (!enqueue(() -> {
            try {
                result.complete(runConfirmed(action, accounts));
            } catch (RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        })) {
            result.completeExceptionally(new RejectedExecutionException("Balance queue unavailable"));
        } else {
            for (UUID account : accounts) {
                confirmedWrites.merge(account, 1, Integer::sum);
            }
        }
        return result;
    }

    private <T> T runConfirmed(Supplier<T> action, UUID[] accounts) {
        try {
            return action.get();
        } finally {
            synchronized (this) {
                for (UUID account : accounts) {
                    confirmedWrites.compute(account, (id, count) -> count == 1 ? null : count - 1);
                }
            }
        }
    }

    synchronized CompletableFuture<Boolean> submitBatch(Supplier<Boolean> action) {
        batches++;
        return submit(action).whenComplete((success, error) -> {
            synchronized (this) {
                batches--;
            }
        });
    }

    // Synchronous economy APIs cannot yield to a callback. Only use this path when
    // the local cache is authoritative (single server, caching enabled).
    synchronized BalanceMutationResult saveCached(PlayerData player, Boolean add, BigDecimal amount,
                                                   Function<PlayerData, BalanceMutationResult> save) {
        UUID uid = player.getUniqueId();
        BigDecimal before = player.getBalance();
        CachedWrites writes = cachedWrites.get(uid);
        // A logout and reload may have read the database before a pending debit committed.
        if (batches != 0 || confirmedWrites.containsKey(uid) || Cache.pds.get(uid) != player
                || (writes != null && writes.owner != player)) {
            return BalanceMutationResult.failure(BalanceMutationResult.Status.DATABASE_ERROR, before);
        }
        BigDecimal after = add == null ? amount : add ? before.add(amount) : before.subtract(amount);
        if (Boolean.FALSE.equals(add) && after.signum() < 0) {
            return BalanceMutationResult.failure(BalanceMutationResult.Status.INSUFFICIENT_FUNDS, before);
        }
        if (!Boolean.FALSE.equals(add) && DataFormat.isMAX(after)) {
            return BalanceMutationResult.failure(BalanceMutationResult.Status.MAX_BALANCE, before);
        }

        PlayerData snapshot = new PlayerData(uid, player.getName(), before);
        if (!enqueue(() -> {
            BalanceMutationResult result = null;
            try {
                result = save.apply(snapshot);
            } finally {
                finishCached(snapshot, add, amount, result);
            }
        })) {
            return BalanceMutationResult.failure(BalanceMutationResult.Status.DATABASE_ERROR, before);
        }
        cachedWrites.computeIfAbsent(uid, ignored -> new CachedWrites(player)).count++;
        player.setBalance(after);
        return BalanceMutationResult.success(after, null);
    }

    private void finishCached(PlayerData snapshot, Boolean add, BigDecimal amount, BalanceMutationResult result) {
        UUID uid = snapshot.getUniqueId();
        boolean failed = result == null || !result.isSuccess();
        synchronized (this) {
            // Older completions must not roll back a newer queued balance.
            boolean last = --cachedWrites.get(uid).count == 0;
            if (last) {
                cachedWrites.remove(uid);
            }
            if (failed) {
                Cache.removefromCache(uid);
            } else if (last) {
                Cache.pds.computeIfPresent(uid, (id, player) -> {
                    player.setBalance(result.getBalance());
                    return player;
                });
            }
        }
        if (failed) {
            warning.accept("PostgreSQL balance write failed for " + uid
                    + " (" + (add == null ? "SET" : add ? "DEPOSIT" : "WITHDRAW") + " " + amount
                    + ", " + (result == null ? "exception" : result.getStatus()) + ")");
        }
    }

    private boolean enqueue(Runnable action) {
        if (DataMigration.isRunning()) {
            return false;
        }
        try {
            worker.execute(() -> {
                try {
                    action.run();
                } finally {
                    synchronized (this) {
                        pending--;
                    }
                }
            });
            pending++;
            return true;
        } catch (RejectedExecutionException ex) {
            return false;
        }
    }

    synchronized boolean isIdle() {
        return pending == 0;
    }

    public void shutdown() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(30, TimeUnit.SECONDS)) {
                warning.accept("Timed out draining PostgreSQL balance writes");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
