/*
 *  This file (CommandPay.java) is a part of project XConomy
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
package me.yic.xconomy.command.core;

import me.yic.xconomy.AdapterManager;
import me.yic.xconomy.XConomyLoad;
import me.yic.xconomy.adapter.comp.CPlayer;
import me.yic.xconomy.adapter.comp.CSender;
import me.yic.xconomy.data.BalanceMutationResult;
import me.yic.xconomy.data.BalanceTransferResult;
import me.yic.xconomy.data.DataCon;
import me.yic.xconomy.data.DataFormat;
import me.yic.xconomy.data.syncdata.PlayerData;
import me.yic.xconomy.depend.NonPlayerPlugin;
import me.yic.xconomy.info.MessageConfig;
import me.yic.xconomy.info.PermissionINFO;
import me.yic.xconomy.lang.MessagesManager;
import me.yic.xconomy.task.ReceivePerCheck;

import java.math.BigDecimal;
import java.util.UUID;

public class CommandPay extends CommandCore{
    public static boolean onCommand(CSender sender, String commandName, String[] args) {
        if (!sender.isPlayer()) {
            sendMessages(sender, PREFIX + MessagesManager.systemMessage("<gold>控制台无法使用该指令"));
            return true;
        }

        if (!sender.isOp()) {
            if (!PermissionINFO.getGlobalPayment()) {
                sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
                return true;
            }

            if (PermissionINFO.getPaymentPermission(sender.toPlayer().getUniqueId()) == null) {
                if (!(sender.hasPermission("xconomy.user.pay"))) {
                    sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
                    return true;
                }
            } else if (!PermissionINFO.getPaymentPermission(sender.toPlayer().getUniqueId())) {
                sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
                return true;
            }
        }

        if (args.length != 2) {
            sendUsage(sender, "usage_pay", "%command%", commandName);
            return true;
        }

        if (NonPlayerPlugin.SimpleCheckNonPlayerAccount(args[0])) {
            sendMessages(sender, PREFIX + translateColorCodes(MessageConfig.NO_ACCOUNT));
            return true;
        }

        if (sender.getName().equalsIgnoreCase(args[0])) {
            sendMessages(sender, PREFIX + translateColorCodes("pay_self"));
            return true;
        }

        BigDecimal amount = parseAmount(args[1]);
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            sendMessages(sender, PREFIX + translateColorCodes("invalid_amount"));
            return true;
        }

        UUID senderUid = sender.toPlayer().getUniqueId();
        BigDecimal taxamount = amount.multiply(XConomyLoad.Config.PAYMENT_TAX);
        String command = commandName + " " + args[0] + " " + amount;
        withPlayer(sender, args[0], false, player -> {
            UUID targetUid = player.getUniqueId();
            if (!PermissionINFO.getRPaymentPermission(targetUid)
                    || (AdapterManager.foundvaultOfflinePermManager
                    && !ReceivePerCheck.hasreceivepermission(AdapterManager.PLUGIN.getplayer(player), targetUid))) {
                sendMessages(sender, PREFIX + translateColorCodes("no_receive_permission"));
                return;
            }
            balanceTask(sender, () -> DataCon.transferPlayerData(senderUid, targetUid, taxamount, amount, command),
                    result -> reportTransfer(sender, player, amount, taxamount, result), senderUid, targetUid);
        });
        return true;
    }

    private static void reportTransfer(CSender sender, PlayerData player, BigDecimal amount, BigDecimal taxamount,
                                       BalanceTransferResult result) {
        if (!result.isSuccess()) {
            if (result.getStatus() == BalanceMutationResult.Status.MAX_BALANCE) {
                sendMessages(sender, PREFIX + translateColorCodes("over_maxnumber"));
            } else if (result.getStatus() == BalanceMutationResult.Status.INSUFFICIENT_FUNDS) {
                sendMessages(sender, PREFIX + translateColorCodes("pay_fail")
                        .replace("%amount%", DataFormat.shown(taxamount)));
            } else if (result.getStatus() == BalanceMutationResult.Status.NOT_FOUND) {
                sendMessages(sender, PREFIX + translateColorCodes(MessageConfig.NO_ACCOUNT));
            } else {
                balanceError(sender);
            }
            return;
        }

        String amountFormatted = DataFormat.shown(amount);
        sendMessages(sender, PREFIX + translateColorCodes("pay")
                .replace("%player%", player.getName())
                .replace("%amount%", amountFormatted));
        String message = PREFIX + translateColorCodes("pay_receive")
                .replace("%player%", sender.getName())
                .replace("%amount%", amountFormatted);
        CPlayer target = AdapterManager.PLUGIN.getplayer(player);
        if (target.isOnline()) {
            target.sendMessage(message);
        } else {
            broadcastSendMessage(false, player, message);
        }
    }
}
