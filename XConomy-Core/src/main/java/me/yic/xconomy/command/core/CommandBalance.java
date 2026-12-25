/*
 *  This file (CommandBalance.java) is a part of project XConomy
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
import me.yic.xconomy.data.DataCon;
import me.yic.xconomy.data.DataFormat;
import me.yic.xconomy.data.syncdata.PlayerData;
import me.yic.xconomy.info.MessageConfig;
import me.yic.xconomy.lang.MessagesManager;
import me.yic.xconomy.utils.UUIDMode;

import java.math.BigDecimal;
import java.util.UUID;

public class CommandBalance extends CommandCore{

    /**
     * 从原始 args 中提取 flag 参数，返回去除 flag 后的纯位置参数列表。
     * 支持的 flag：
     *   -s  静默给予（不给目标玩家发消息）
     *   -q  后台静默（执行者和目标都不发消息，适合脚本）
     *   -r <原因...>  写入原因（-r 之后的所有词拼成原因）
     */
    private static class ParsedArgs {
        final String[] positional; // 去掉 flag 后的位置参数
        final boolean silent;      // -s
        final boolean quiet;       // -q
        final String reason;       // -r 后面的文字，null 表示未指定

        ParsedArgs(String[] positional, boolean silent, boolean quiet, String reason) {
            this.positional = positional;
            this.silent = silent;
            this.quiet = quiet;
            this.reason = reason;
        }
    }

    static ParsedArgs parseArgs(String[] args) {
        java.util.List<String> pos = new java.util.ArrayList<>();
        boolean silent = false;
        boolean quiet  = false;
        StringBuilder reason = null;

        // 已知的 flag 集合，用于判断 -r 的终止边界
        java.util.Set<String> KNOWN_FLAGS = new java.util.HashSet<>(
                java.util.Arrays.asList("-s", "-q", "-r"));

        for (int i = 0; i < args.length; i++) {
            String tok = args[i].toLowerCase();
            switch (tok) {
                case "-s":
                    silent = true;
                    break;
                case "-q":
                    quiet = true;
                    break;
                case "-r":
                    // 消耗后续词直到遇到下一个已知 flag 或末尾
                    reason = new StringBuilder();
                    for (int j = i + 1; j < args.length; j++) {
                        if (KNOWN_FLAGS.contains(args[j].toLowerCase())) {
                            i = j - 1; // 回退，让外层循环处理这个 flag
                            break;
                        }
                        if (reason.length() > 0) reason.append(" ");
                        reason.append(args[j]);
                        i = j; // 推进外层索引
                    }
                    break;
                default:
                    pos.add(args[i]);
            }
        }

        return new ParsedArgs(
                pos.toArray(new String[0]),
                silent,
                quiet,
                reason != null ? reason.toString().trim() : null
        );
    }

    public static boolean onCommand(CSender sender, String commandName, String[] rawArgs) {
        // 先解析 flag，得到纯位置参数
        ParsedArgs parsed = parseArgs(rawArgs);
        String[] args = parsed.positional;

        // 判断命令类型和长度
        int argsLength = args.length;
        
        // 处理原因消息
        StringBuilder reasonmessages = null;
        if (sender.isOp() | sender.hasPermission("xconomy.admin.give")
                | sender.hasPermission("xconomy.admin.take") | sender.hasPermission("xconomy.admin.set")) {
            // 优先使用 -r flag 指定的原因
            if (parsed.reason != null) {
                reasonmessages = new StringBuilder(parsed.reason);
            }
        }

        // 根据参数长度和类型决定处理方式
        if (argsLength == 0) {
            // /money - 查询自己余额
            return handleSelfBalance(sender);

        }

        if (args[0].equalsIgnoreCase("look")) {
            if (argsLength != 2) {
                sendUsage(sender, "usage_balance_look", "%command%", commandName);
                return true;
            }
            return handleOtherBalance(sender, args[1]);
        }

        String subCommand = args[0].toLowerCase();
        if (!subCommand.equals("give") && !subCommand.equals("take") && !subCommand.equals("set")) {
            sendUsage(sender, "usage_balance_subcommand", "%command%", commandName);
            return true;
        }

        if (argsLength < 3) {
            sendUsage(sender, argsLength == 2 && args[1].equals("*")
                            ? "usage_balance_batch" : "usage_balance_single",
                    "%command%", commandName, "%operation%", subCommand);
            return true;
        }

        if (args[1].equals("*")) {
            return handleBatchOperation(sender, commandName, args, parsed, reasonmessages);
        }

        return handleSinglePlayerOperation(sender, commandName, args, parsed, reasonmessages);
    }

    /**
     * 处理查询自己余额: /money
     */
    private static boolean handleSelfBalance(CSender sender) {
        if (!sender.isPlayer()) {
            sendMessages(sender, PREFIX + MessagesManager.systemMessage("<gold>控制台无法使用该指令"));
            return true;
        }

        if (!(sender.isOp() || sender.hasPermission("xconomy.user.balance"))) {
            sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
            return true;
        }

        UUID uid = sender.toPlayer().getUniqueId();
        balanceTask(sender, () -> DataCon.getPlayerData(uid), player -> {
            if (player == null) {
                sendMessages(sender, PREFIX + translateColorCodes(MessageConfig.NO_ACCOUNT));
                return;
            }
            sendMessages(sender, PREFIX + translateColorCodes("balance")
                    .replace("%balance%", DataFormat.shown(player.getBalance())));
        });
        return true;
    }

    /**
     * 处理查询其他玩家余额: /money look <玩家>
     */
    private static boolean handleOtherBalance(CSender sender, String targetName) {
        if (!(sender.isOp() || sender.hasPermission("xconomy.user.balance.other"))) {
            sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
            return true;
        }

        balanceTask(sender, () -> DataCon.getPlayerData(targetName), player -> {
            if (player == null) {
                sendMessages(sender, PREFIX + translateColorCodes(MessageConfig.NO_ACCOUNT));
                return;
            }
            sendMessages(sender, PREFIX + translateColorCodes("balance_other")
                    .replace("%player%", player.getName())
                    .replace("%balance%", DataFormat.shown(player.getBalance())));
        });
        return true;
    }

    /**
     * 处理单个玩家操作: /money give <玩家> <金额> [flags]
     */
    private static boolean handleSinglePlayerOperation(CSender sender, String commandName, 
                                                       String[] args, ParsedArgs parsed, 
                                                       StringBuilder reasonmessages) {
        String operation = args[0].toLowerCase();
        if (!(sender.isOp() || sender.hasPermission("xconomy.admin." + operation))) {
            sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
            return true;
        }
        if (check()) {
            sendMessages(sender, PREFIX + MessagesManager.systemMessage("<red>BC模式开启的情况下,无法在无人的服务器中使用OP命令"));
            return true;
        }

        BigDecimal amount = parseAmount(args[2]);
        if (amount == null || amount.signum() < 0 || (amount.signum() == 0 && !operation.equals("set"))) {
            sendMessages(sender, PREFIX + translateColorCodes("invalid_amount"));
            return true;
        }
        String senderName = sender.isPlayer() ? sender.getName() : translateColorCodes("console_name");
        Boolean add = operation.equals("set") ? null : operation.equals("give");
        withPlayer(sender, args[1], true, player -> {
            UUID uid = player.getUniqueId();
            String command = "[" + senderName + "] " + commandName + " " + operation + " "
                    + player.getName() + " " + amount + (reasonmessages == null ? "" : " " + reasonmessages);
            balanceTask(sender, () -> DataCon.changePlayerDataConfirmed(
                    "ADMIN_COMMAND", uid, amount, add, command, reasonmessages),
                    result -> reportChange(sender, player, operation, amount, parsed, reasonmessages, result), uid);
        });
        return true;
    }

    private static void reportChange(CSender sender, PlayerData player, String operation, BigDecimal amount,
                                     ParsedArgs parsed, StringBuilder reason, BalanceMutationResult result) {
        String realname = player.getName();
        String amountFormatted = DataFormat.shown(amount);
        if (!result.isSuccess()) {
            switch (result.getStatus()) {
                case INSUFFICIENT_FUNDS:
                    sendMessages(sender, PREFIX + translateColorCodes("money_take_fail")
                            .replace("%player%", realname).replace("%amount%", amountFormatted));
                    break;
                case MAX_BALANCE:
                    sendMessages(sender, PREFIX + translateColorCodes("over_maxnumber"));
                    CPlayer target = AdapterManager.PLUGIN.getplayer(player);
                    if (target.isOnline()) {
                        sendMessages(target, PREFIX + translateColorCodes("over_maxnumber_receive"));
                    }
                    break;
                case NOT_FOUND:
                    sendMessages(sender, PREFIX + translateColorCodes(MessageConfig.NO_ACCOUNT));
                    break;
                default:
                    balanceError(sender);
            }
            return;
        }

        String key = "money_" + operation;
        if (!parsed.quiet) {
            sendMessages(sender, PREFIX + translateColorCodes(key)
                    .replace("%player%", realname).replace("%amount%", amountFormatted));
        }
        if (parsed.silent || parsed.quiet) {
            return;
        }
        String message;
        if (reason != null && reason.length() > 0) {
            message = PREFIX + reason;
        } else if (checkMessage(key + "_receive")) {
            message = PREFIX + translateColorCodes(key + "_receive")
                    .replace("%player%", realname).replace("%amount%", amountFormatted)
                    .replace("%balance%", DataFormat.shown(result.getBalance()));
        } else {
            return;
        }
        CPlayer target = AdapterManager.PLUGIN.getplayer(player);
        if (target.isOnline()) {
            target.sendMessage(message);
        } else {
            broadcastSendMessage(false, player, message);
        }
    }

    /**
     * 处理批量操作: /money give * <all|online> <金额> [原因]
     */
    private static boolean handleBatchOperation(CSender sender, String commandName, 
                                                String[] args, ParsedArgs parsed, 
                                                StringBuilder reasonmessages) {
        if (!(sender.isOp() | sender.hasPermission("xconomy.admin.give")
                | sender.hasPermission("xconomy.admin.take")
                | sender.hasPermission("xconomy.admin.set"))) {
            sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
            return true;
        }

        String subCommand = args[0].toLowerCase();
        String scope = args[2]; // "all" or "online"
        
        if (args.length < 4) {
            sendUsage(sender, "usage_balance_batch", "%command%", commandName,
                    "%operation%", subCommand);
            return true;
        }

        if (!(scope.equalsIgnoreCase("all") | scope.equalsIgnoreCase("online"))) {
            sendUsage(sender, "usage_balance_batch", "%command%", commandName,
                    "%operation%", subCommand);
            return true;
        }

        if (XConomyLoad.Config.UUIDMODE.equals(UUIDMode.SEMIONLINE) && scope.equalsIgnoreCase("online")) {
            sendMessages(sender, PREFIX + MessagesManager.systemMessage("<red>该指令不支持在半正版模式中使用"));
            return true;
        }

        if (scope.equalsIgnoreCase("online") && AdapterManager.PLUGIN.getOnlinePlayersisEmpty()) {
            sendMessages(sender, PREFIX + translateColorCodes("no_online_players"));
            return true;
        }

        if (check()) {
            sendMessages(sender, PREFIX + MessagesManager.systemMessage("<red>BC模式开启的情况下,无法在无人的服务器中使用OP命令"));
            return true;
        }

        String amountStr = args[3];
        BigDecimal amount = parseAmount(amountStr);
        if (amount == null || amount.compareTo(BigDecimal.ZERO) < 0
                || (!subCommand.equals("set") && amount.compareTo(BigDecimal.ZERO) <= 0)) {
            sendMessages(sender, PREFIX + translateColorCodes("invalid_amount"));
            return true;
        }

        String amountFormatted = DataFormat.shown(amount);
        String target = scope.equalsIgnoreCase("online")
                ? translateColorCodes("online_players")
                : translateColorCodes("all_players");

        // 构建原因：优先使用 -r flag，其次使用位置参数
        if (reasonmessages == null && args.length >= 5) {
            reasonmessages = new StringBuilder();
            for (int i = 4; i < args.length; i++) {
                if (i > 4) reasonmessages.append(" ");
                reasonmessages.append(args[i]);
            }
        }

        String senderName = sender.isPlayer() ? sender.getName() : translateColorCodes("console_name");
        String com = "[" + senderName + "] " + commandName + " " + subCommand + " * " + scope + " " + amount;
        if (reasonmessages != null) {
            com += " " + reasonmessages;
        }

        if (!(sender.isOp() || sender.hasPermission("xconomy.admin." + subCommand))) {
            sendMessages(sender, PREFIX + translateColorCodes("no_permission"));
            return true;
        }
        Boolean add = subCommand.equals("set") ? null : subCommand.equals("give");
        String reason = reasonmessages == null ? "" : reasonmessages.toString();
        DataCon.changeallplayerdata(scope, "ADMIN_COMMAND", amount, add, com, reasonmessages, saved -> {
            if (!saved) {
                balanceError(sender);
                return;
            }
            sendMessages(sender, PREFIX + translateColorCodes("money_" + subCommand)
                    .replace("%player%", target)
                    .replace("%amount%", amountFormatted));
            if (!reason.isEmpty()) {
                String message = PREFIX + reason;
                AdapterManager.PLUGIN.broadcastMessage(message);
                broadcastSendMessage(true, null, message);
            }
        });
        return true;
    }
}
