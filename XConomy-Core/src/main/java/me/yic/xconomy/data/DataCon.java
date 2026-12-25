/*
 *  This file (DataCon.java) is a part of project XConomy
 *  Copyright (C) YiC and contributors
 *
 *  This program is free software: you can redistribute it and/or modify it
 *  under the terms of the GNU General Public License as published by the
 *  Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful, but
 *  WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 *  or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 *  for more details.
 *
 *  You should have received a copy of the GNU General Public License along
 *  with this program.  If not, see <http://www.gnu.org/licenses/>.
 *
 */
package me.yic.xconomy.data;

import me.yic.xconomy.AdapterManager;
import me.yic.xconomy.XConomy;
import me.yic.xconomy.XConomyLoad;
import me.yic.xconomy.adapter.comp.CPlayer;
import me.yic.xconomy.adapter.comp.CallAPI;
import me.yic.xconomy.data.caches.Cache;
import me.yic.xconomy.data.caches.CacheNonPlayer;
import me.yic.xconomy.data.redis.RedisPublisher;
import me.yic.xconomy.data.syncdata.PlayerData;
import me.yic.xconomy.data.syncdata.SyncBalanceAll;
import me.yic.xconomy.data.syncdata.SyncData;
import me.yic.xconomy.data.syncdata.SyncDelData;
import me.yic.xconomy.data.tracking.TraceManager;
import me.yic.xconomy.info.MessageConfig;
import me.yic.xconomy.info.RecordInfo;
import me.yic.xconomy.info.SyncChannalType;
import me.yic.xconomy.utils.SendPluginMessage;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.function.Consumer;

public class DataCon {
    public static final PostgresBalanceQueue POSTGRES =
            new PostgresBalanceQueue(message -> XConomy.getInstance().logger(null, 1, message));

    private static final Object[] ACCOUNT_LOCKS = new Object[256];

    static {
        for (int i = 0; i < ACCOUNT_LOCKS.length; i++) {
            ACCOUNT_LOCKS[i] = new Object();
        }
    }

    public static PlayerData getPlayerData(UUID uuid) {
        return getPlayerDatai(uuid);
    }

    public static PlayerData getPlayerData(String username) {
        return getPlayerDatai(username);
    }

    public static BigDecimal getAccountBalance(String account) {
        BigDecimal bal = null;
        if (XConomyLoad.Config.DISABLE_CACHE){
            return DataLink.getBalNonPlayer(account);
        }
        if (CacheNonPlayer.CacheContainsKey(account)) {
            bal = CacheNonPlayer.getBalanceFromCacheOrDB(account);
        }
        if (bal == null){
            bal =  DataLink.getBalNonPlayer(account);
        }
        return bal;
    }

    private static <T> PlayerData getPlayerDatai(T u) {
        PlayerData pd = null;

        if (XConomyLoad.Config.DISABLE_CACHE) {
            return DataLink.getPlayerData(u);
        }

        if (Cache.CacheContainsKey(u)) {
            pd = Cache.getDataFromCache(u);
        }
        if (pd == null){
            pd = DataLink.getPlayerData(u);
        }
        return pd;
    }

    public static int getPlayerHiddenState(UUID uid) {
        if (Cache.phids.containsKey(uid)){
            return Cache.phids.get(uid);
        }
        if (DataLink.getPlayerData(uid) != null) {
            return Cache.phids.get(uid);
        }
        return 1;
    }
    public static void removePlayerHiddenState(UUID uid) {
        Cache.phids.remove(uid);
    }

    public static void deletePlayerData(PlayerData pd) {
        DataLink.deletePlayerData(pd.getUniqueId());
        Cache.removefromCache(pd.getUniqueId());

        if (!(pd instanceof SyncDelData) && XConomyLoad.getSyncData_Enable()) {
            SendMessTask(new SyncDelData(pd));
        }

        CPlayer cp = AdapterManager.PLUGIN.getplayer(pd);
        if(cp.isOnline()){
            cp.kickPlayer(AdapterManager.translateColorCodes("prefix") + " "
                    + AdapterManager.translateColorCodes(MessageConfig.DELETE_DATA));
        }
    }

    public static boolean hasaccountdatacache(String name) {
        return CacheNonPlayer.CacheContainsKey(name);
    }

    public static void deletedatafromcache(UUID u) {
        Cache.deleteDataFromCache(u);
    }

    public static boolean containinfieldslist(String name) {
        if (XConomyLoad.Config.NON_PLAYER_ACCOUNT_SUBSTRING != null) {
            for (String field : XConomyLoad.Config.NON_PLAYER_ACCOUNT_SUBSTRING) {
                if (name.contains(field)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static BigDecimal changeplayerdata(final String type, final UUID uid, final BigDecimal amount, final Boolean isAdd, final String command, final Object comment) {
        BalanceMutationResult result = changePlayerData(type, uid, amount, isAdd, command, comment);
        return result.getBalance();
    }

    public static BalanceMutationResult changePlayerData(final String type, final UUID uid,
                                                         final BigDecimal amount, final Boolean isAdd,
                                                         final String command, final Object comment) {
        if (XConomyLoad.DConfig.canasync && XConomyLoad.DConfig.isPostgreSQL()
                && !XConomyLoad.getSyncData_Enable()) {
            PlayerData pd = getPlayerData(uid);
            if (pd == null) {
                return BalanceMutationResult.failure(BalanceMutationResult.Status.NOT_FOUND, BigDecimal.ZERO);
            }
            RecordInfo record = createRecordInfo(type, pd.getUniqueId(), isAdd, command, comment);
            BigDecimal before = pd.getBalance();
            BalanceMutationResult accepted = POSTGRES.saveCached(pd, isAdd, amount,
                    snapshot -> persist(snapshot, isAdd, amount, record));
            if (accepted.isSuccess()) {
                CallAPI.CallPlayerAccountEvent(pd.getUniqueId(), pd.getName(), before, amount, isAdd, record);
            }
            return accepted;
        }
        return changePlayerDataConfirmed(type, uid, amount, isAdd, command, comment);
    }

    private static BalanceMutationResult persist(PlayerData player, Boolean isAdd, BigDecimal amount, RecordInfo record) {
        prepareTrace(isAdd, record);
        BalanceMutationResult result = DataLink.save(player, isAdd, amount, record);
        if (result.isSuccess()) {
            recordLastIncome(isAdd, record, result.getTransactionId());
        }
        return result;
    }

    public static BalanceMutationResult changePlayerDataConfirmed(String type, UUID uid, BigDecimal amount,
                                                                  Boolean isAdd, String command, Object comment) {
        synchronized (getAccountLock(uid)) {
            PlayerData pd = getPlayerData(uid);
            if (pd == null) {
                return BalanceMutationResult.failure(BalanceMutationResult.Status.NOT_FOUND, BigDecimal.ZERO);
            }

            UUID accountUid = pd.getUniqueId();
            BigDecimal oldBalance = pd.getBalance();
            if (Boolean.FALSE.equals(isAdd) && oldBalance.compareTo(amount) < 0) {
                return BalanceMutationResult.failure(BalanceMutationResult.Status.INSUFFICIENT_FUNDS, oldBalance);
            }
            if (Boolean.TRUE.equals(isAdd) && DataFormat.isMAX(oldBalance.add(amount))) {
                return BalanceMutationResult.failure(BalanceMutationResult.Status.MAX_BALANCE, oldBalance);
            }
            RecordInfo recordInfo = createRecordInfo(type, accountUid, isAdd, command, comment);
            CallAPI.CallPlayerAccountEvent(accountUid, pd.getName(), oldBalance, amount, isAdd, recordInfo);

            BalanceMutationResult result = persist(pd, isAdd, amount, recordInfo);

            if (!result.isSuccess()) {
                if (result.getStatus() != BalanceMutationResult.Status.DATABASE_ERROR
                        && result.getBalance() != null) {
                    Cache.updateIntoCache(accountUid, pd, result.getBalance(), oldBalance);
                }
                return result;
            }

            Cache.updateIntoCache(accountUid, pd, result.getBalance(), oldBalance);
            if (XConomyLoad.getSyncData_Enable()) {
                syncBalance(pd, oldBalance);
            }
            return result;
        }
    }

    public static BalanceTransferResult transferPlayerData(UUID senderUid, UUID targetUid,
                                                           BigDecimal senderAmount, BigDecimal targetAmount,
                                                           String command) {
        int senderLockIndex = getAccountLockIndex(senderUid);
        int targetLockIndex = getAccountLockIndex(targetUid);
        Object firstLock = ACCOUNT_LOCKS[Math.min(senderLockIndex, targetLockIndex)];
        Object secondLock = ACCOUNT_LOCKS[Math.max(senderLockIndex, targetLockIndex)];

        synchronized (firstLock) {
            if (firstLock == secondLock) {
                return transferPlayerDataLocked(senderUid, targetUid, senderAmount, targetAmount, command);
            }
            synchronized (secondLock) {
                return transferPlayerDataLocked(senderUid, targetUid, senderAmount, targetAmount, command);
            }
        }
    }

    private static BalanceTransferResult transferPlayerDataLocked(UUID senderUid, UUID targetUid,
                                                                  BigDecimal senderAmount,
                                                                  BigDecimal targetAmount,
                                                                  String command) {
        PlayerData sender = getPlayerData(senderUid);
        PlayerData target = getPlayerData(targetUid);
        if (sender == null || target == null) {
            return BalanceTransferResult.failure(BalanceMutationResult.Status.NOT_FOUND,
                    sender == null ? BigDecimal.ZERO : sender.getBalance(),
                    target == null ? BigDecimal.ZERO : target.getBalance());
        }

        BigDecimal oldSenderBalance = sender.getBalance();
        BigDecimal oldTargetBalance = target.getBalance();
        if (oldSenderBalance.compareTo(senderAmount) < 0) {
            return BalanceTransferResult.failure(BalanceMutationResult.Status.INSUFFICIENT_FUNDS,
                    oldSenderBalance, oldTargetBalance);
        }
        if (DataFormat.isMAX(oldTargetBalance.add(targetAmount))) {
            return BalanceTransferResult.failure(BalanceMutationResult.Status.MAX_BALANCE,
                    oldSenderBalance, oldTargetBalance);
        }
        RecordInfo senderRecord = createRecordInfo("PLAYER_COMMAND", senderUid, false, command,
                "PAY_SEND:" + targetUid);
        RecordInfo targetRecord = createRecordInfo("PLAYER_COMMAND", targetUid, true, command,
                "PAY_RECEIVE:" + senderUid);

        CallAPI.CallPlayerAccountEvent(senderUid, sender.getName(), oldSenderBalance,
                senderAmount, false, senderRecord);
        CallAPI.CallPlayerAccountEvent(targetUid, target.getName(), oldTargetBalance,
                targetAmount, true, targetRecord);

        prepareTrace(false, senderRecord);
        prepareTrace(true, targetRecord);
        BalanceTransferResult result = DataLink.transfer(sender, target,
                senderAmount, targetAmount, senderRecord, targetRecord);

        if (!result.isSuccess()) {
            if (result.getStatus() != BalanceMutationResult.Status.DATABASE_ERROR) {
                Cache.updateIntoCache(senderUid, sender, result.getSenderBalance(), oldSenderBalance);
                Cache.updateIntoCache(targetUid, target, result.getTargetBalance(), oldTargetBalance);
            }
            return result;
        }

        Cache.updateIntoCache(senderUid, sender, result.getSenderBalance(), oldSenderBalance);
        Cache.updateIntoCache(targetUid, target, result.getTargetBalance(), oldTargetBalance);
        recordLastIncome(true, targetRecord, result.getTargetTransactionId());
        if (XConomyLoad.getSyncData_Enable()) {
            syncBalance(sender, oldSenderBalance);
            syncBalance(target, oldTargetBalance);
        }
        return result;
    }

    private static void syncBalance(PlayerData player, BigDecimal oldBalance) {
        if (XConomyLoad.Config.SYNCDATA_TYPE == SyncChannalType.BUNGEECORD && !AdapterManager.checkisMainThread()) {
            PlayerData snapshot = new PlayerData(player.getUniqueId(), player.getName(), player.getBalance());
            snapshot.setVerifyBalance(oldBalance);
            AdapterManager.PLUGIN.runTask(() -> SendMessTask(snapshot));
        } else {
            SendMessTask(player);
        }
    }

    private static RecordInfo createRecordInfo(String type, UUID uid, Boolean isAdd,
                                               String command, Object comment) {
        RecordInfo recordInfo = new RecordInfo(type, command, comment);
        if (comment instanceof String) {
            String commentValue = (String) comment;
            try {
                if (commentValue.startsWith("PAY_SEND:")) {
                    recordInfo.withTracking(uid, UUID.fromString(commentValue.substring(9)), "PAY_SEND");
                } else if (commentValue.startsWith("PAY_RECEIVE:")) {
                    recordInfo.withTracking(UUID.fromString(commentValue.substring(12)), uid, "PAY_RECEIVE");
                }
            } catch (IllegalArgumentException ignored) {
            }
        }

        if (recordInfo.getTransactionType() == null) {
            if ("ADMIN_COMMAND".equals(type)) {
                recordInfo.withTracking(Boolean.FALSE.equals(isAdd) ? uid : null,
                        Boolean.FALSE.equals(isAdd) ? null : uid,
                        isAdd == null ? "ADMIN_SET" : isAdd ? "ADMIN_GIVE" : "ADMIN_TAKE");
            } else if ("PLUGIN_API".equals(type)) {
                recordInfo.withTracking(Boolean.FALSE.equals(isAdd) ? uid : null,
                        Boolean.FALSE.equals(isAdd) ? null : uid,
                        isAdd == null ? "PLUGIN_API_SET" : isAdd ? "PLUGIN_API_GIVE" : "PLUGIN_API_TAKE");
            } else if ("PLUGIN".equals(type)) {
                recordInfo.withTracking(Boolean.FALSE.equals(isAdd) ? uid : null,
                        Boolean.FALSE.equals(isAdd) ? null : uid,
                        isAdd == null ? "PLUGIN_SET" : isAdd ? "PLUGIN_GIVE" : "PLUGIN_TAKE");
            }
        }

        return recordInfo;
    }

    private static void prepareTrace(Boolean isAdd, RecordInfo record) {
        if (XConomyLoad.isTransactionTrackingEnabled() && isAdd != null) {
            // Cache misses query the record table. Resolve the parent in write order.
            record.withTraceInfo(TraceManager.generateTraceId(), TraceManager.getLastIncome(record.getFromUid()));
        }
    }

    private static void recordLastIncome(Boolean isAdd, RecordInfo recordInfo, Long transactionId) {
        if (XConomyLoad.isTransactionTrackingEnabled() && transactionId != null
                && Boolean.TRUE.equals(isAdd) && recordInfo.getToUid() != null) {
            TraceManager.recordLastIncome(recordInfo.getToUid(), transactionId);
        }
    }

    private static Object getAccountLock(UUID uid) {
        return ACCOUNT_LOCKS[getAccountLockIndex(uid)];
    }

    private static int getAccountLockIndex(UUID uid) {
        return (uid.hashCode() & Integer.MAX_VALUE) % ACCOUNT_LOCKS.length;
    }

    @SuppressWarnings("ConstantConditions")
    public static void changeaccountdata(final String type, final String u, final BigDecimal amount, final Boolean isAdd, final String command) {
        BigDecimal newvalue = amount;
        BigDecimal balance = getAccountBalance(u);

        RecordInfo ri = new RecordInfo(type, command, null);

        CallAPI.CallNonPlayerAccountEvent(u, balance, amount, isAdd, type);
        if (isAdd != null) {
            if (isAdd) {
                newvalue = balance.add(amount);
            } else {
                newvalue = balance.subtract(amount);
            }
        }
        CacheNonPlayer.insertIntoCache(u, newvalue);

        if (XConomyLoad.DConfig.canasync && AdapterManager.checkisMainThread()) {
            final BigDecimal fnewvalue = newvalue;
            AdapterManager.runTaskAsynchronously(() -> DataLink.saveNonPlayer(u, amount, fnewvalue, isAdd, ri));
        } else {
            DataLink.saveNonPlayer(u, amount, newvalue, isAdd, ri);
        }
    }

    public static void changeallplayerdata(String targettype, String type, BigDecimal amount, Boolean isAdd,
                                           String command, StringBuilder comment) {
        changeallplayerdata(targettype, type, amount, isAdd, command, comment, ignored -> {});
    }

    public static void changeallplayerdata(String targettype, String type, BigDecimal amount, Boolean isAdd,
                                           String command, StringBuilder comment, Consumer<Boolean> reply) {
        RecordInfo ri = new RecordInfo(type, command, comment);
        DataLink.saveAllAsync(targettype, amount, isAdd, ri).whenComplete((success, error) -> {
            if (error != null) {
                error.printStackTrace();
            }
            AdapterManager.PLUGIN.runTask(() -> {
                boolean saved = error == null && Boolean.TRUE.equals(success);
                if (saved && XConomyLoad.getSyncData_Enable()) {
                    SendMessTask(new SyncBalanceAll(targettype.equalsIgnoreCase("all"), isAdd, amount));
                }
                reply.accept(saved);
            });
        });
    }

    public static void baltop() {
        Cache.baltop.clear();
        Cache.baltop_papi.clear();
        sumbal();
        DataLink.getTopBal();
    }


    public static void sumbal() {
        Cache.sumbalance = DataFormat.formatString(DataLink.getBalSum());
    }


    public static void SendMessTask(SyncData pd) {
        if (XConomyLoad.Config.SYNCDATA_TYPE.equals(SyncChannalType.REDIS)) {
            RedisPublisher.publishmessage(pd.toByteArray(XConomy.syncversion).toByteArray());
        }else if (XConomyLoad.Config.SYNCDATA_TYPE.equals(SyncChannalType.BUNGEECORD)) {
            SendPluginMessage.SendMessTask("xconomy:acb", pd);
        }
    }

}
