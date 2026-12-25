package me.yic.xconomy.data;

import me.yic.xconomy.data.caches.Cache;
import me.yic.xconomy.data.syncdata.PlayerData;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class PostgresBalanceQueueTest {
    private final List<String> warnings = new ArrayList<>();
    private final PostgresBalanceQueue queue = new PostgresBalanceQueue(warnings::add);
    private final UUID id = UUID.randomUUID();
    private final PlayerData player = new PlayerData(id, "Alex", BigDecimal.TEN);
    private final CountDownLatch release = new CountDownLatch(1);
    private BigDecimal previousMax;

    @Before
    public void setUp() {
        previousMax = DataFormat.maxNumber;
        DataFormat.maxNumber = BigDecimal.valueOf(100);
        Cache.pds.put(id, player);
    }

    @After
    public void tearDown() {
        release.countDown();
        queue.shutdown();
        Cache.pds.remove(id);
        DataFormat.maxNumber = previousMax;
    }

    @Test(timeout = 5000)
    public void slowWriteDoesNotBlockCallerOrOverwriteLaterBalance() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch finishSecond = new CountDownLatch(1);
        List<BigDecimal> previousBalances = new ArrayList<>();
        try {
            BalanceMutationResult debit = queue.saveCached(player, false, BigDecimal.ONE, snapshot -> {
                previousBalances.add(snapshot.getBalance());
                started.countDown();
                await(release);
                return BalanceMutationResult.success(BigDecimal.valueOf(9), 1L);
            });
            assertTrue(started.await(1, TimeUnit.SECONDS));
            assertEquals(BigDecimal.valueOf(9), debit.getBalance());
            assertEquals(BigDecimal.valueOf(9), player.getBalance());
            assertFalse(queue.isIdle());
            assertTrue(queue.saveCached(player, null, BigDecimal.valueOf(20), snapshot -> {
                previousBalances.add(snapshot.getBalance());
                secondStarted.countDown();
                await(finishSecond);
                return BalanceMutationResult.success(BigDecimal.valueOf(20), 2L);
            }).isSuccess());
            assertEquals(BigDecimal.valueOf(20), player.getBalance());
            assertEquals(1L, secondStarted.getCount());
            release.countDown();
            assertTrue(secondStarted.await(1, TimeUnit.SECONDS));
            assertEquals(BigDecimal.valueOf(20), player.getBalance());
            assertEquals(java.util.Arrays.asList(BigDecimal.TEN, BigDecimal.valueOf(9)), previousBalances);
        } finally {
            finishSecond.countDown();
        }
    }

    @Test(timeout = 5000)
    public void rejectsOverdraftAndOverflowWithoutIssuingSql() {
        assertEquals(BalanceMutationResult.Status.INSUFFICIENT_FUNDS,
                queue.saveCached(player, false, BigDecimal.valueOf(11), ignored -> failWrite()).getStatus());
        assertEquals(BalanceMutationResult.Status.MAX_BALANCE,
                queue.saveCached(player, true, BigDecimal.valueOf(91), ignored -> failWrite()).getStatus());
        assertEquals(BigDecimal.TEN, player.getBalance());
        assertTrue(queue.isIdle());
    }

    @Test(timeout = 5000)
    public void commandWaitsForCommitWithoutBlockingSubmissionOrAllowingDoubleSpend() throws Exception {
        UUID other = UUID.randomUUID();
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Boolean> result = queue.submit(() -> {
            started.countDown();
            await(release);
            return false;
        }, other, id);
        assertTrue(started.await(1, TimeUnit.SECONDS));
        assertFalse(result.isDone());
        assertFalse(queue.saveCached(player, false, BigDecimal.ONE, ignored -> failWrite()).isSuccess());
        assertEquals(BigDecimal.TEN, player.getBalance());
        release.countDown();
        assertFalse(result.get(1, TimeUnit.SECONDS));
        queue.shutdown();
        assertTrue(queue.isIdle());
        assertFalse(queue.saveCached(player, true, BigDecimal.ONE, ignored -> failWrite()).isSuccess());
        assertEquals(BigDecimal.TEN, player.getBalance());
    }

    @Test(timeout = 5000)
    public void shutdownDrainsAndReconcilesWithDatabaseBalance() {
        queue.saveCached(player, true, BigDecimal.ONE, ignored ->
                BalanceMutationResult.success(BigDecimal.valueOf(12), 1L));
        queue.shutdown();
        assertEquals(BigDecimal.valueOf(12), player.getBalance());
        assertTrue(warnings.isEmpty());
    }

    @Test(timeout = 5000)
    public void failedWriteInvalidatesCacheAndLogsTheAccount() {
        queue.saveCached(player, false, BigDecimal.ONE, snapshot ->
                BalanceMutationResult.failure(BalanceMutationResult.Status.DATABASE_ERROR, snapshot.getBalance()));
        queue.shutdown();
        assertFalse(Cache.pds.containsKey(id));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains(id.toString()));
    }

    @Test(timeout = 5000)
    public void rejoiningCannotSpendAnUncommittedDebitTwice() {
        queue.saveCached(player, false, BigDecimal.TEN, ignored -> {
            await(release);
            return BalanceMutationResult.success(BigDecimal.ZERO, 1L);
        });
        PlayerData reloaded = new PlayerData(id, "Alex", BigDecimal.TEN);
        Cache.pds.put(id, reloaded);
        assertFalse(queue.saveCached(reloaded, false, BigDecimal.TEN, ignored -> failWrite()).isSuccess());
        release.countDown();
        queue.shutdown();
        assertEquals(BigDecimal.ZERO, reloaded.getBalance());
    }

    @Test(timeout = 5000)
    public void batchRunsAfterAcceptedChangesAndHoldsOffStaleWrites() throws Exception {
        queue.saveCached(player, true, BigDecimal.ONE, ignored -> {
            await(release);
            return BalanceMutationResult.success(BigDecimal.valueOf(11), 1L);
        });
        CompletableFuture<Boolean> batch = queue.submitBatch(() -> player.getBalance().intValueExact() == 11);
        assertFalse(batch.isDone());
        assertFalse(queue.saveCached(player, false, BigDecimal.ONE, ignored -> failWrite()).isSuccess());
        release.countDown();
        assertTrue(batch.get(1, TimeUnit.SECONDS));
        assertTrue(queue.saveCached(player, false, BigDecimal.ONE, ignored ->
                BalanceMutationResult.success(BigDecimal.TEN, 2L)).isSuccess());
    }

    private static BalanceMutationResult failWrite() {
        throw new AssertionError("unexpected write");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
