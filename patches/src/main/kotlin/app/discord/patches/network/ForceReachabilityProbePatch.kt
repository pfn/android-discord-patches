package app.discord.patches.network

import app.discord.patches.banner.DiscordConstants
import app.discord.patches.hermes.HermesBundle
import app.discord.patches.hermes.fail
import app.morphe.patcher.patch.resourcePatch

/**
 * Makes Discord actively recover from its wedged "Waiting for network..." state instead of
 * latching it until force-kill.
 *
 * The wedge: Discord's connectivity hub (utils/native/NetworkUtils.tsx) keeps one
 * module-level flag, seeded once from the boot-time NetInfo.fetch() and then only written
 * from native connectivity events, branched on the delivered state's isConnected. If the
 * app boots while the 5G radio wakes (or misses the back-online event), the flag latches
 * false: every later delivery is classified offline, the gateway's reconnect is told the
 * network is down, message stores stop fetching - while the network itself is fine.
 *
 * Two edits, both value-only (no new code paths are activated, nothing new is called):
 *
 *  B. NetworkUtils.notifyListeners() is the ONE subscriber of every NetInfo state delivery.
 *     Its opening GetById(state.isConnected) decides which callback list fires: online
 *     callbacks (gateway reconnects) or offline callbacks (gateway stands down, banner
 *     shows). Overwrite that 6-byte GetById with LoadConstTrue x3 so EVERY delivery
 *     dispatches the online path - the gateway's own retry loop runs and connects (the
 *     network is actually fine), and the offline kill-switch never fires.
 *
 *  C. NetworkUtils.isOnline() is the only reader of the latched flag (banner store,
 *     fetch gating). Overwrite its 9-byte body with an unconditional `return true`.
 *
 * Not armed: NetInfo's fetch-probe loop. Discord's NetInfo fork stripped the probe config
 * the dead path expects (reachabilityShouldRun is undefined); arming it crashed the chat
 * with "undefined is not a function" on the first native connectivity event.
 *
 * Known issue: one "undefined is not a function" error was observed on this build ~100s
 * after launch (recovered on restart, not reproduced since) - a network-state delivery
 * racing a not-yet-initialized callback, presumably. Native events fire often on mobile,
 * so recovery remains delivery-driven.
 *
 * Trade-off: in genuine offline (airplane mode) Discord keeps attempting to connect on its
 * own backoff instead of showing a clean offline state - the aggressive behavior requested.
 *
 * Self-locating: 'Network status changed: isConnected:' has exactly one referencing function
 * (notifyListeners); 'NetworkUtils' has exactly one (its factory), and isOnline is the
 * unique 9-byte CreateClosure child reading flag slot 8. Verified by re-parsing; anything
 * unrecognized fails loudly naming what to update.
 *
 * Gate history: 354.12 - Stable (offsets verified by the offline simulator
 * scripts/hbc/sim_netinfo2.py).
 */
val forceReachabilityProbePatch = resourcePatch(
    name = "Aggressive network recovery",
    description = "Discord treats every network-state delivery as recoverable and reconnects " +
        "instead of latching an offline state until force-killed (fixes stuck " +
        "\"Waiting for network...\" on mobile).",
    default = true,
) {
    compatibleWith(DiscordConstants.COMPATIBILITY_DISCORD)

    execute {
        val bundle = get("assets/index.android.bundle", true)
        val bytes = bundle.readBytes()
        val hbc = HermesBundle(bytes)

        fun requireSid(name: String): Int {
            val sid = hbc.stringId(name)
            if (sid < 0) {
                fail("Aggressive network recovery FAILED: string '$name' missing from the " +
                    "bundle string table - update ForceReachabilityProbePatch.kt")
            }
            return sid
        }

        fun soleFinder(sid: Int, label: String): Int {
            val refs = hbc.findersOf(sid).filter { hbc.refsString(hbc.decode(it), sid) }
            if (refs.size != 1) {
                fail("Aggressive network recovery FAILED: ${refs.size} functions reference " +
                    "$label (want exactly 1) - update ForceReachabilityProbePatch.kt")
            }
            return refs[0]
        }

        // ---- Edit B: every state delivery dispatches the online path ----
        val sidLog = requireSid("Network status changed: isConnected:")
        val sidIsConnected = requireSid("isConnected")
        val notifyFid = soleFinder(sidLog, "the 'Network status changed' log string")
        run {
            val ins = hbc.decode(notifyFid)
            val fnStart = hbc.funcs[notifyFid].off
            val site = ins.firstOrNull { it.off - fnStart < 20 && it.op.name == "GetById" && it.vals[3] == sidIsConnected }
                ?: fail("Aggressive network recovery FAILED: no GetById(isConnected) near the " +
                        "entry of the notify function (fid $notifyFid) - update ForceReachabilityProbePatch.kt")
            // GetById = op + dst + src + cacheIdx + UInt16 sid = 6 bytes
            if (site.len != 6 || bytes[site.off].toInt() and 0xFF != OPCODE_GET_BY_ID) {
                fail("Aggressive network recovery FAILED: notify isConnected read at ${site.off} " +
                    "is ${site.len} bytes, expected a 6-byte GetById - update ForceReachabilityProbePatch.kt")
            }
            val d = site.vals[0]
            val edit = byteArrayOf(OPCODE_LOAD_CONST_TRUE.toByte(), d.toByte(), OPCODE_LOAD_CONST_TRUE.toByte(),
                d.toByte(), OPCODE_LOAD_CONST_TRUE.toByte(), d.toByte())
            edit.forEachIndexed { k, b -> bytes[site.off + k] = b }
            println("Aggressive network recovery: notifyListeners (fid $notifyFid) dispatches " +
                "online on every network state")
        }

        // ---- Edit C: isOnline() returns true unconditionally ----
        val sidNetworkUtils = requireSid("NetworkUtils")
        val factoryFid = soleFinder(sidNetworkUtils, "'NetworkUtils'")
        val onlineFid = run {
            val ins = hbc.decode(factoryFid)
            val children = ins.filter { it.op.name == "CreateClosure" || it.op.name == "CreateClosureLongIndex" }
                .map { it.vals.last() }
            val cands = children.filter { hbc.funcs[it].size == 9 }
            if (cands.size != 1) {
                fail("Aggressive network recovery FAILED: ${cands.size} 9-byte closures in the " +
                    "NetworkUtils factory (want exactly 1: isOnline) - update ForceReachabilityProbePatch.kt")
            }
            val fid = cands[0]
            val body = hbc.decode(fid)
            val names = body.map { it.op.name }
            if (names != listOf("GetParentEnvironment", "LoadFromEnvironment", "Ret") ||
                body[1].vals[2] != ONLINE_FLAG_SLOT
            ) {
                fail("Aggressive network recovery FAILED: 9-byte closure at fid $fid is " +
                    "$names, not the isOnline flag reader - update ForceReachabilityProbePatch.kt")
            }
            fid
        }
        run {
            val edit = byteArrayOf(
                OPCODE_LOAD_CONST_TRUE.toByte(), 0,
                OPCODE_RET.toByte(), 0,
                OPCODE_MOV.toByte(), 0, 0,
                OPCODE_LOAD_CONST_UNDEFINED.toByte(), 0,
            )
            edit.forEachIndexed { k, b -> bytes[hbc.funcs[onlineFid].off + k] = b }
            println("Aggressive network recovery: NetworkUtils.isOnline (fid $onlineFid) always online")
        }

        // ---- Self-check: re-parse and validate both sites ----
        val verify = HermesBundle(bytes)
        run {
            val notify = verify.decode(notifyFid)
            val notifyStart = verify.funcs[notifyFid].off
            if (notify.firstOrNull { it.off - notifyStart < 20 && it.op.name == "LoadConstTrue" } == null ||
                notify.last().op.name != "Ret"
            ) {
                fail("Aggressive network recovery FAILED: notify patch not verified after re-parse")
            }
            val online = verify.decode(onlineFid)
            val onlineStart = verify.funcs[onlineFid].off
            if (online.map { it.op.name } != listOf("LoadConstTrue", "Ret", "Mov", "LoadConstUndefined") ||
                online.last().off + online.last().len - onlineStart != 9
            ) {
                fail("Aggressive network recovery FAILED: isOnline patch not verified after re-parse")
            }
        }

        bundle.writeBytes(bytes)
        println("Aggressive network recovery: notifyListeners (fid $notifyFid) + isOnline (fid $onlineFid) patched")
    }
}

// HBC98 opcode bytes (scripts/hbc/ops.txt, verified against HermesOpcodes.kt):
private const val OPCODE_GET_BY_ID = 69
private const val OPCODE_LOAD_CONST_TRUE = 149
private const val OPCODE_LOAD_CONST_UNDEFINED = 147
private const val OPCODE_RET = 118
private const val OPCODE_MOV = 16
/** NetworkUtils' latched connectivity flag lives in this closure-environment slot. */
private const val ONLINE_FLAG_SLOT = 8
