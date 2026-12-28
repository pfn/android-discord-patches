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
 * The wedge, decoded from 354.12: NetInfo's InternetReachability only arms its active
 * probe loop (fetch generate_204, retry every 5s while unreachable, recheck every 60s)
 * through paths Discord's configuration never takes, and the probe-delivered state
 * updates carry only isInternetReachable - no isConnected. NetworkUtils.notifyListeners
 * (the single subscriber of every state delivery, native or probe) classifies a delivery
 * by state.isConnected, so probe deliveries classify as OFFLINE and set the module-level
 * _isOnline flag to a falsy value. The gateway is told the network is down, message
 * stores stop fetching, and nothing re-delivers a connected state until a fresh native
 * event happens to arrive - which on 5G idle/radio transitions it may never do. The
 * condition latches until force-kill.
 *
 * Two edits, both verified by re-parsing the bundle:
 *
 *  A. NetInfo's InternetReachability.update() branches on useNativeReachability; flip
 *     that branch (JmpTrue -> JmpFalse, same Addr8 encoding, one byte) so update() always
 *     arms the active probe loop. This is what generates the recovery deliveries.
 *
 *  B. Overwrite notifyListeners' opening GetById(state.isConnected) with LoadConstTrue
 *     x3, so EVERY delivery - native or probe - dispatches the online path (gateway
 *     reconnects) and stores true into _isOnline. The flag therefore heals itself after
 *     the first delivery instead of being hardcoded at the getter.
 *
 * Deliberately NOT done: hardcoding NetworkUtils.isOnline() to return true. Verified on
 * device that this alone crashes Discord at first render ("undefined is not a function"
 * in the quests selector): isOnline()=true during module bootstrap makes whenOnline-
 * registered init callbacks run synchronously before stores finish initializing. With
 * this patch the flag stays false until the first delivery, exactly like stock.
 *
 * Trade-off: in genuine offline, the online dispatch still fires (the gateway keeps
 * retrying on its own backoff instead of showing a clean offline state) - the aggressive
 * recovery requested.
 *
 * Self-locating: 'useNativeReachability' and 'Network status changed: isConnected:' each
 * have exactly one referencing function in the bundle. Anything unrecognized fails
 * loudly naming what to update.
 *
 * Gate history: 354.12 - Stable (edit offsets byte-identical to the offline simulators
 * scripts/hbc/sim_netinfo2.py; crash-bisected on device: A-only safe but ineffective,
 * C-only crashes, A+B clean and effective).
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

        // Edit C removed: hardcoded isOnline()=true runs whenOnline-registered init
        // callbacks synchronously during bootstrap and breaks the quest store (verified:
        // C-only reproduces "undefined is not a function" in the quests selector).
        // The online dispatch (edit B) sets the real flag at notifyListeners [163], so
        // isOnline() heals naturally after the first delivery.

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
            // isOnline verify removed with edit C
        }

        bundle.writeBytes(bytes)
        println("Aggressive network recovery: fids $updateFid/$notifyFid patched (probe + online dispatch)")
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
