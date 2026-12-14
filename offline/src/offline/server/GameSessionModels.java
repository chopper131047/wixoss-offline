package offline.server;

import offline.common.PacketUtil.ParsedPacket;

import java.util.ArrayList;
import java.util.List;

/**
 * Protocol record models and stateless action/packet helpers used by {@link GameSession}.
 */
final class GameSessionModels {

    private GameSessionModels() {}

    static final class PushEntry {
        final int targetRole;
        final int orderId;
        final String wirePacket;
        int retriesLeft = 8;

        PushEntry(int targetRole, int orderId, String wirePacket) {
            this.targetRole = targetRole;
            this.orderId = orderId;
            this.wirePacket = wirePacket;
        }
    }

    static final class ActionMeta {
        final int orderId;
        final String actionName;
        final int turnPlayerId;
        final int turnCount;
        final String hint;
        final int role;
        final int cid;
        final String loc;
        final int owner;
        final int zidx;
        final int zsize;
        final int winner;

        ActionMeta(int orderId, String actionName, int turnPlayerId, int turnCount,
                   String hint, int role, int cid, String loc, int owner, int zidx, int zsize, int winner) {
            this.orderId = orderId;
            this.actionName = actionName;
            this.turnPlayerId = turnPlayerId;
            this.turnCount = turnCount;
            this.hint = hint;
            this.role = role;
            this.cid = cid;
            this.loc = loc;
            this.owner = owner;
            this.zidx = zidx;
            this.zsize = zsize;
            this.winner = winner;
        }
    }

    static final class DinfoMeta {
        final int roleId;
        final int numToRequest;
        final String position;
        List<AuthoritativeGameState.CardRecord> snapshot;

        DinfoMeta(int roleId, int numToRequest, String position) {
            this.roleId = roleId;
            this.numToRequest = numToRequest;
            this.position = position;
        }
    }

    static final class CardHintMeta {
        final int cid;
        final String loc;
        final int owner;

        CardHintMeta(int cid, String loc, int owner) {
            this.cid = cid;
            this.loc = loc != null ? loc : "";
            this.owner = owner;
        }
    }

    static final class ChoiceSubmission {
        final int chooserRole;
        final String token;
        final List<String> rawArgs; // args after keyHash and orderId
        final List<String> expandedArgs; // eagerly expanded hidden-zone tokens at submission time

        ChoiceSubmission(int chooserRole, String token, List<String> rawArgs, List<String> expandedArgs) {
            this.chooserRole = chooserRole;
            this.token = token;
            this.rawArgs = rawArgs;
            this.expandedArgs = expandedArgs;
        }
    }

    static final class WaitingRq {
        final int requesterRole;
        final int orderId;
        final String actionName;

        WaitingRq(int requesterRole, int orderId, String actionName) {
            this.requesterRole = requesterRole;
            this.orderId = orderId;
            this.actionName = actionName;
        }
    }

    static final class ResolvedSharedResult {
        final List<String> hostArgs;
        final List<String> guestArgs;

        ResolvedSharedResult(List<String> hostArgs, List<String> guestArgs) {
            this.hostArgs = hostArgs;
            this.guestArgs = guestArgs;
        }
    }

    static boolean canResolveViaCardHint(String actionName) {
        return !isPairedChoiceAction(actionName) || "ActionDiscard".equals(actionName);
    }

    static boolean isPairedChoiceAction(String actionName) {
        switch (actionName) {
            case "ActionPlayerChoiceInteger":
            case "ActionPlayerChoiceString":
            case "ActionPlayerChoiceCard":
            case "ActionPlayerChoiceCardSearch":
            case "ActionPlayerChoiceZone":
            case "ActionEffectDecideLifeBurst":
            case "ActionEffectWaitReorder":
            case "ActionEnerPay":
            case "ActionGrow":
            case "ActionExceed":
            case "ActionDiscard":
            case "ActionEnerCharge":
                return true;
            default:
                return false;
        }
    }

    static boolean isUnpairedDeckAction(String actionName, ActionMeta meta) {
        return "ActionEnerCharge".equals(actionName)
                && meta != null && meta.hint != null && meta.hint.startsWith("ENER_CHARGE;");
    }

    static List<String> extractTailArgs(ParsedPacket pp, int startIdx) {
        List<String> list = new ArrayList<>();
        for (int i = startIdx; i < pp.argCount(); i++) {
            list.add(pp.arg(i));
        }
        return list;
    }

    static int parseIntSafe(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
