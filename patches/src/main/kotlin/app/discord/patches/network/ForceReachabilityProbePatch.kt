package app.discord.patches.network

import app.discord.patches.banner.DiscordConstants
import app.discord.patches.hermes.HermesBundle
import app.discord.patches.hermes.HermesBundle.Instr
import app.discord.patches.hermes.fail
import app.morphe.patcher.patch.resourcePatch

/**
 * Makes Discord actively recover from its wedged "network unavailable" state instead of
 * latching it until force-kill.
 *
 * The wedge: Discord's connectivity hub (utils/native/NetworkUtils.tsx) keeps one
 * module-level flag, set once from the boot-time NetInfo.fetch() and then only from
 * native connectivity events, with no polling of its own. If the app boots while the
 * 5G radio is still waking (or misses the "back online" event), the flag latches false:
 * the gateway's reconnect attempts are told the network is down, message stores stop
 * fetching, the banner persists - while the network itself is fine.
 *
 * Three edits, all verified by re-parsing the bundle:
 *
 *  A. NetInfo's InternetReachability.update() branches on useNativeReachability; Discord's
 *     config takes the passive path (mirror the OS flag, never probe). Flip that branch
 *     (JmpTrue -> JmpFalse, same Addr8 encoding) so update() always arms the active probe
 *     loop: fetch generate_204, retry every 5s while it fails, recheck every 60s while it
 *     works. This is what generates recovery events after a wedge.
 *
 *  B. NetworkUtils.notifyListeners() is the ONE subscriber of every NetInfo state delivery
 *     (native events AND probe results both flow through it). It branches on the delivered
 *     state's isConnected - which in a wedge is the stale false - and dispatches offline
 *     callbacks (telling the gateway to stand down) instead of online ones. Overwrite its
 *     opening GetById(state.isConnected) with LoadConstTrue x3 so every delivery dispatches
 *     the online path: the gateway reconnects, and the offline kill-switch never fires.
 *
 *  C. NetworkUtils.isOnline() is the only reader of the latched flag and the gate used by
 *     the banner store and reconnect logic. Overwrite its 9-byte body with an unconditional
 *     `return true` (LoadConstTrue r0; Ret r0; dead Mov/LoadConstUndefined padding to keep
 *     the instruction stream decodable).
 *
 * Trade-off: in genuine offline (airplane mode) Discord keeps attempting to connect on its
 * own backoff instead of showing a clean offline state - the aggressive behavior requested.
 *
 * Self-locating: 'useNativeReachability', 'Network status changed: isConnected:' and
 * 'NetworkUtils' each have exactly one referencing function in the bundle; the isOnline
 * body is the unique 9-byte CreateClosure child of the NetworkUtils factory. Anything
 * unrecognized fails loudly naming what to update.
 *
 * Gate history: 354.12 - Stable (offsets verified byte-identical by the offline simulator
 * scripts/hbc/sim_netinfo2.py).
 */
val forceReachabilityProbePatch = resourcePatch(
    name = "Aggressive network recovery",
    description = "Discord actively probes the network and reconnects instead of latching an " +
        "offline state until force-killed (fixes stuck \"Waiting for network...\" on mobile).",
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

        // ---- Edit A: arm NetInfo's active probe loop ----
        val sidProbe = requireSid("useNativeReachability")
        val updateFid = soleFinder(sidProbe, "'useNativeReachability'")
        run {
            val ins = hbc.decode(updateFid)
            var branch: Instr? = null
            for ((idx, i) in ins.withIndex()) {
                if (i.op.name != "GetById" || i.vals[3] != sidProbe) continue
                for (j in 1..2) {
                    val j2 = ins.getOrNull(idx + j) ?: break
                    if (j2.op.name == "JmpTrue") { branch = j2; break }
                    if (j2.op.name == "JmpTrueLong") {
                        fail("Aggressive network recovery FAILED: branch after " +
                            "'useNativeReachability' is JmpTrueLong at ${j2.off}, expected the " +
                            "8-bit JmpTrue shape - update ForceReachabilityProbePatch.kt")
                    }
                }
                if (branch != null) break
            }
            val jump = branch ?: fail(
                "Aggressive network recovery FAILED: no JmpTrue branch follows the " +
                    "'useNativeReachability' read in fid $updateFid - update ForceReachabilityProbePatch.kt"
            )
            if (bytes[jump.off].toInt() and 0xFF != OPCODE_JMP_TRUE) {
                fail("Aggressive network recovery FAILED: opcode at ${jump.off} is not JmpTrue - " +
                    "update ForceReachabilityProbePatch.kt")
            }
            bytes[jump.off] = OPCODE_JMP_FALSE.toByte()
            println("Aggressive network recovery: InternetReachability.update (fid $updateFid) " +
                "always probes; retries every 5s while unreachable")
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

        // ---- Self-check: re-parse and validate all three sites ----
        val verify = HermesBundle(bytes)
        run {
            val ins = verify.decode(updateFid)
            val flipped = ins.firstOrNull { it.op.name == "JmpFalse" }
            if (flipped == null || flipped.off + 1 == 0) {
                fail("Aggressive network recovery FAILED: probe branch not JmpFalse after patch")
            }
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
        println("Aggressive network recovery: fids $updateFid/$notifyFid/$onlineFid patched")
    }
}

// HBC98 opcode bytes (scripts/hbc/ops.txt, verified against HermesOpcodes.kt):
private const val OPCODE_JMP_TRUE = 176
private const val OPCODE_JMP_FALSE = 178
private const val OPCODE_GET_BY_ID = 69
private const val OPCODE_LOAD_CONST_TRUE = 149
private const val OPCODE_LOAD_CONST_UNDEFINED = 147
private const val OPCODE_RET = 118
private const val OPCODE_MOV = 16
/** NetworkUtils' latched connectivity flag lives in this closure-environment slot. */
private const val ONLINE_FLAG_SLOT = 8
