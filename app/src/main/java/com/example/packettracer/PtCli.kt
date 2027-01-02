package com.example.packettracer

/**
 * Small offline IOS-style & Windows-style CLI that inspects and (when Read/Write mode is enabled)
 * edits the in-memory network with full validation for spelling errors, unknown commands,
 * ambiguous abbreviations, wrong CLI modes, missing parameters, and invalid values.
 */
class PtCli(val original: PtNet) {
    var net = original
        private set
    var writeMode = false

    private data class Session(val mode: String = ">", val header: String? = null)
    private data class Entry(val dev: String, val header: String?, val cmd: String)

    private val sessions = mutableMapOf<String, Session>()
    private val log = mutableListOf<Entry>()
    private val savedStartup = mutableMapOf<String, List<String>>()

    fun reset() {
        net = original
        sessions.clear()
        log.clear()
        savedStartup.clear()
    }

    fun hasEdits(): Boolean = net != original || savedStartup.isNotEmpty()

    fun savedStartupFor(name: String): String? = savedStartup[name]?.joinToString("\n")

    fun device(name: String) = net.devices.first { it.name == name }

    private fun isHost(d: PtNetDevice) = d.type == "Pc" || d.type == "Server"

    fun prompt(name: String): String {
        val d = device(name)
        if (!d.power) return "$name(off)>"
        if (isHost(d)) return "C:\\>"
        val m = (sessions[name] ?: Session()).mode
        return name + if (m == ">" || m == "#") m else "($m)#"
    }

    fun script(): String = log.groupBy { it.dev }.entries.joinToString("\n\n") { (dev, list) ->
        if (isHost(device(dev))) "! $dev\n" + list.joinToString("\n") { it.cmd }
        else buildString {
            append("! $dev\nenable\nconfigure terminal\n")
            var last: String? = null
            for (e in list) {
                if (e.header != last) {
                    if (last != null) append("exit\n")
                    e.header?.let { append("$it\n") }
                    last = e.header
                }
                if (e.cmd != e.header) append("${e.cmd}\n")
            }
            append("end\nwrite memory")
        }
    }

    private fun update(d: PtNetDevice) {
        net = net.copy(devices = net.devices.map { if (it.name == d.name) d else it })
    }

    fun run(name: String, input: String): String {
        val d = device(name)
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed == "?" || trimmed.equals("help", ignoreCase = true)) {
            return if (isHost(d)) HOST_HELP else iosHelp(sessions[name]?.mode ?: ">", writeMode)
        }
        if (isHost(d)) return host(d, trimmed)

        val rawTokens = trimmed.split(Regex("\\s+"))
        var s = sessions[name] ?: Session()

        // Power handling
        if (!d.power) {
            if (isPowerOnCmd(rawTokens)) {
                if (!writeMode) return READ_ONLY
                update(d.copy(power = true))
                log.add(Entry(name, null, "power on"))
                return "Powered on $name."
            }
            return "% Device $name is powered off. Type 'power on' (in Read/Write mode) to turn it on."
        }
        if (isPowerOnCmd(rawTokens)) {
            if (!writeMode) return READ_ONLY
            return "$name is already powered on."
        }
        if (isPowerOffCmd(rawTokens)) {
            if (!writeMode) return READ_ONLY
            update(d.copy(power = false))
            sessions.remove(name)
            log.add(Entry(name, null, "power off"))
            return "Powered off $name."
        }

        val inExec = s.mode == ">" || s.mode == "#"

        // Handle `do <exec-command>` from any config mode
        if (rawTokens[0].equals("do", ignoreCase = true)) {
            if (inExec) {
                return caretError(
                    trimmed, 0,
                    "\"do\" is only used inside configuration modes (e.g. (config)#). Run the command directly here."
                )
            }
            if (rawTokens.size < 2) {
                return "% Incomplete command. Usage: do <exec command> (e.g. do show running-config, do ping <target>)"
            }
            val innerText = trimmed.substringAfter(rawTokens[0]).trimStart()
            return runExecCommand(d, s, innerText, rawTokens.drop(1), viaDo = true)
        }

        // Handle EXEC commands when in '>' or '#'
        if (inExec) {
            return runExecCommand(d, s, trimmed, rawTokens, viaDo = false)
        }

        // Inside a config mode: end / exit work even to leave config view
        val firstRes = resolveKeyword(rawTokens[0], listOf("end", "exit"))
        if (firstRes is MatchResult.Matched) {
            if (rawTokens.size > 1) {
                return caretError(trimmed, 1, "Unexpected argument \"${rawTokens[1]}\" after \"${firstRes.value}\".")
            }
            sessions[name] = if (firstRes.value == "end") {
                Session("#")
            } else {
                Session(if (s.mode == "config") "#" else "config")
            }
            return ""
        }

        // If user typed an EXEC command like `show ...` directly in config mode without `do`, give a clear tip
        val execCheck = resolveKeyword(rawTokens[0], EXEC_VERBS)
        if (execCheck is MatchResult.Matched && execCheck.value in setOf("show", "ping", "write", "copy")) {
            return caretError(
                trimmed, 0,
                "Command \"${execCheck.value}\" is an EXEC command. From (${s.mode})# mode, prefix it with \"do\" (e.g. \"do $trimmed\") or type \"end\" first."
            )
        }

        if (!writeMode) return READ_ONLY

        return runConfigCommand(d, s, trimmed, rawTokens)
    }

    private fun runExecCommand(
        d: PtNetDevice,
        s: Session,
        rawLine: String,
        rawTokens: List<String>,
        viaDo: Boolean
    ): String {
        val candidates = if (viaDo) {
            DO_EXEC_VERBS
        } else if (s.mode == ">") {
            USER_EXEC_VERBS
        } else {
            PRIV_EXEC_VERBS
        }

        val verbMatch = resolveKeyword(rawTokens[0], candidates)
        val verb = when (verbMatch) {
            is MatchResult.Matched -> verbMatch.value
            is MatchResult.Ambiguous -> {
                return caretError(
                    rawLine, 0,
                    "% Ambiguous command: \"${rawTokens[0]}\" (matches: ${verbMatch.options.joinToString(", ")})"
                )
            }
            MatchResult.None -> {
                // Check if valid in another mode to give a better hint
                val privOnly = if (s.mode == ">") resolveKeyword(rawTokens[0], PRIV_ONLY_VERBS) else MatchResult.None
                if (privOnly is MatchResult.Matched) {
                    return caretError(
                        rawLine, 0,
                        "Command \"${privOnly.value}\" requires Privileged EXEC (#) mode. Type \"enable\" first."
                    )
                }
                val cfgCmd = resolveKeyword(rawTokens[0], TOP_VERBS + SUB_ALL_VERBS)
                if (cfgCmd is MatchResult.Matched) {
                    val hint = if (s.mode == ">") "Type \"enable\", then \"configure terminal\" first."
                    else "Enter global config mode with \"configure terminal\" first."
                    return caretError(rawLine, 0, "\"${cfgCmd.value}\" is a configuration command. $hint")
                }
                val sug = bestSuggestion(rawTokens[0], candidates + TOP_VERBS + SUB_ALL_VERBS)
                val msg = if (sug != null) {
                    "Unknown or misspelled command \"${rawTokens[0]}\". Did you mean \"$sug\"?"
                } else {
                    "Unknown command \"${rawTokens[0]}\". Type ? for available commands."
                }
                return caretError(rawLine, 0, msg)
            }
        }

        return when (verb) {
            "enable" -> {
                if (rawTokens.size > 1) {
                    return caretError(rawLine, 1, "Unexpected argument \"${rawTokens[1]}\" after \"enable\".")
                }
                sessions[d.name] = Session("#")
                ""
            }
            "disable" -> {
                if (rawTokens.size > 1) {
                    return caretError(rawLine, 1, "Unexpected argument \"${rawTokens[1]}\" after \"disable\".")
                }
                sessions[d.name] = Session(">")
                ""
            }
            "exit" -> {
                if (rawTokens.size > 1) {
                    return caretError(rawLine, 1, "Unexpected argument \"${rawTokens[1]}\" after \"exit\".")
                }
                sessions[d.name] = Session(">")
                ""
            }
            "configure" -> {
                if (rawTokens.size < 2) {
                    return "% Incomplete command. Usage: configure terminal"
                }
                when (val sub = resolveKeyword(rawTokens[1], listOf("terminal"))) {
                    is MatchResult.Matched -> {
                        if (rawTokens.size > 2) {
                            return caretError(rawLine, 2, "Unexpected extra argument \"${rawTokens[2]}\". Usage: configure terminal")
                        }
                        if (!writeMode) return READ_ONLY
                        sessions[d.name] = Session("config")
                        ""
                    }
                    else -> {
                        val sug = bestSuggestion(rawTokens[1], listOf("terminal"))
                        caretError(
                            rawLine, 1,
                            "Unknown keyword \"${rawTokens[1]}\" after \"configure\"." +
                                (sug?.let { " Did you mean \"$it\"?" } ?: " Expected: terminal")
                        )
                    }
                }
            }
            "show" -> handleShow(d, rawLine, rawTokens)
            "ping" -> handlePingCmd(d, rawLine, rawTokens)
            "write" -> {
                if (rawTokens.size >= 2) {
                    val m = resolveKeyword(rawTokens[1], listOf("memory"))
                    if (m !is MatchResult.Matched || rawTokens.size > 2) {
                        val idx = if (m !is MatchResult.Matched) 1 else 2
                        val sug = if (m !is MatchResult.Matched) bestSuggestion(rawTokens[1], listOf("memory")) else null
                        return caretError(
                            rawLine, idx,
                            "Invalid syntax." + (sug?.let { " Did you mean \"write $it\"?" } ?: " Usage: write memory")
                        )
                    }
                }
                if (!writeMode) return READ_ONLY
                savedStartup[d.name] = d.config
                log.add(Entry(d.name, null, "write memory"))
                "Building configuration...\n[OK] Copied running-config to startup-config (tap Save Copy to write a new file)."
            }
            "copy" -> {
                if (rawTokens.size < 3) {
                    return "% Incomplete command. Usage: copy running-config startup-config"
                }
                val src = resolveKeyword(rawTokens[1], listOf("running-config"))
                if (src !is MatchResult.Matched) {
                    return caretError(
                        rawLine, 1,
                        "Unknown source \"${rawTokens[1]}\"." +
                            (bestSuggestion(rawTokens[1], listOf("running-config"))?.let { " Did you mean \"$it\"?" }
                                ?: " Usage: copy running-config startup-config")
                    )
                }
                val dst = resolveKeyword(rawTokens[2], listOf("startup-config"))
                if (dst !is MatchResult.Matched) {
                    return caretError(
                        rawLine, 2,
                        "Unknown destination \"${rawTokens[2]}\"." +
                            (bestSuggestion(rawTokens[2], listOf("startup-config"))?.let { " Did you mean \"$it\"?" }
                                ?: " Usage: copy running-config startup-config")
                    )
                }
                if (rawTokens.size > 3) {
                    return caretError(rawLine, 3, "Unexpected extra argument \"${rawTokens[3]}\".")
                }
                if (!writeMode) return READ_ONLY
                savedStartup[d.name] = d.config
                log.add(Entry(d.name, null, "copy running-config startup-config"))
                "Building configuration...\n[OK] Copied running-config to startup-config (tap Save Copy to write a new file)."
            }
            else -> caretError(rawLine, 0, "Unsupported EXEC command \"$verb\".")
        }
    }

    private fun handleShow(d: PtNetDevice, rawLine: String, rawTokens: List<String>): String {
        if (rawTokens.size < 2) {
            return "% Incomplete command. Try: show running-config | show startup-config | show ip interface brief | show ip route | show vlan brief"
        }
        val topics = listOf("running-config", "startup-config", "ip", "vlan", "interfaces", "version")
        val topic = when (val m = resolveKeyword(rawTokens[1], topics)) {
            is MatchResult.Matched -> m.value
            is MatchResult.Ambiguous -> return caretError(
                rawLine, 1,
                "% Ambiguous \"show ${rawTokens[1]}\" (matches: ${m.options.joinToString(", ")})"
            )
            MatchResult.None -> {
                val sug = bestSuggestion(rawTokens[1], topics)
                return caretError(
                    rawLine, 1,
                    "Unknown \"show\" option \"${rawTokens[1]}\"." +
                        (sug?.let { " Did you mean \"show $it\"?" } ?: " Valid: ${topics.joinToString(", ")}")
                )
            }
        }
        return when (topic) {
            "running-config" -> {
                if (rawTokens.size > 2) return caretError(rawLine, 2, "Unexpected argument \"${rawTokens[2]}\".")
                d.config.joinToString("\n").ifBlank { "! Running configuration is empty." }
            }
            "startup-config" -> {
                if (rawTokens.size > 2) return caretError(rawLine, 2, "Unexpected argument \"${rawTokens[2]}\".")
                savedStartup[d.name]?.joinToString("\n")
                    ?: original.devices.firstOrNull { it.name == d.name }?.config?.joinToString("\n")
                    ?: "! Startup configuration is empty."
            }
            "interfaces" -> {
                if (rawTokens.size > 2) return caretError(rawLine, 2, "Unexpected argument \"${rawTokens[2]}\".")
                blocks(d, "interface ").joinToString("\n") { (h, body) ->
                    val ip = body.firstOrNull { it.startsWith("ip address ") }?.split(" ")?.getOrNull(2) ?: "unassigned"
                    val state = if ("shutdown" in body) "administratively down" else "up"
                    "${h.removePrefix("interface ")} is $state, IP: $ip"
                }.ifBlank { "No interfaces configured." }
            }
            "version" -> {
                if (rawTokens.size > 2) return caretError(rawLine, 2, "Unexpected argument \"${rawTokens[2]}\".")
                "Cisco IOS Offline Simulator · Device: ${d.name} (${d.type}) · Power: ${if (d.power) "ON" else "OFF"}"
            }
            "vlan" -> {
                if (rawTokens.size >= 3) {
                    val sub = resolveKeyword(rawTokens[2], listOf("brief"))
                    if (sub !is MatchResult.Matched || rawTokens.size > 3) {
                        val idx = if (sub !is MatchResult.Matched) 2 else 3
                        val sug = if (sub !is MatchResult.Matched) bestSuggestion(rawTokens[2], listOf("brief")) else null
                        return caretError(rawLine, idx, "Unknown option." + (sug?.let { " Did you mean \"$it\"?" } ?: ""))
                    }
                }
                val vlans = blocks(d, "vlan ").map { (h, b) ->
                    val id = h.removePrefix("vlan ").trim()
                    val vName = b.firstOrNull { it.startsWith("name ") }?.removePrefix("name ")?.trim() ?: "VLAN$id"
                    "$id\t$vName"
                }
                val accessVlans = blocks(d, "interface ").mapNotNull { (h, b) ->
                    val acc = b.firstOrNull { it.startsWith("switchport access vlan ") }?.substringAfterLast(' ')
                    acc?.let { "$it -> ${h.removePrefix("interface ")}" }
                }
                buildString {
                    appendLine("VLAN  Name / Ports")
                    if (vlans.isEmpty() && accessVlans.isEmpty()) append("1     default")
                    else {
                        vlans.forEach { appendLine(it) }
                        if (accessVlans.isNotEmpty()) append(accessVlans.joinToString("\n"))
                    }
                }.trimEnd()
            }
            "ip" -> {
                if (rawTokens.size < 3) {
                    return "% Incomplete command. Try: show ip interface brief | show ip route"
                }
                val subOpts = listOf("interface", "route")
                when (val sub = resolveKeyword(rawTokens[2], subOpts)) {
                    is MatchResult.Matched -> when (sub.value) {
                        "interface" -> {
                            if (rawTokens.size >= 4) {
                                val br = resolveKeyword(rawTokens[3], listOf("brief"))
                                if (br !is MatchResult.Matched || rawTokens.size > 4) {
                                    val idx = if (br !is MatchResult.Matched) 3 else 4
                                    return caretError(rawLine, idx, "Expected: show ip interface brief")
                                }
                            }
                            blocks(d, "interface ").joinToString("\n") { (h, body) ->
                                val ip = body.firstOrNull { it.startsWith("ip address ") }?.split(" ")?.getOrNull(2) ?: "unassigned"
                                "${h.removePrefix("interface ")}  $ip  ${if ("shutdown" in body) "administratively down" else "up"}"
                            }.ifBlank { "No interfaces configured." }
                        }
                        "route" -> {
                            if (rawTokens.size > 3) return caretError(rawLine, 3, "Unexpected argument \"${rawTokens[3]}\".")
                            val routes = d.config.filter { it.trim().startsWith("ip route ") }
                            val connected = blocks(d, "interface ").mapNotNull { (h, b) ->
                                if ("shutdown" in b) null
                                else b.firstOrNull { it.startsWith("ip address ") }?.let { "C  $it via ${h.removePrefix("interface ")}" }
                            }
                            (connected + routes).joinToString("\n").ifBlank { "Routing table is empty." }
                        }
                        else -> ""
                    }
                    is MatchResult.Ambiguous -> caretError(rawLine, 2, "% Ambiguous: ${sub.options.joinToString(", ")}")
                    MatchResult.None -> {
                        val sug = bestSuggestion(rawTokens[2], subOpts)
                        caretError(rawLine, 2, "Unknown \"show ip\" option \"${rawTokens[2]}\"." + (sug?.let { " Did you mean \"show ip $it\"?" } ?: ""))
                    }
                }
            }
            else -> ""
        }
    }

    private fun handlePingCmd(d: PtNetDevice, rawLine: String, rawTokens: List<String>): String {
        if (rawTokens.size < 2) {
            return "% Incomplete command. Usage: ping <IP address or device name>"
        }
        if (rawTokens.size > 2) {
            return caretError(rawLine, 2, "Unexpected extra argument \"${rawTokens[2]}\". Usage: ping <IP or device name>")
        }
        val target = rawTokens[1]
        if (!isValidIpv4(target) && net.devices.none { it.name.equals(target, ignoreCase = true) }) {
            return caretError(rawLine, 1, "Unrecognized host or invalid IPv4 address \"$target\".")
        }
        return ping(d.name, target)
    }

    private sealed interface ParsedConfigAction {
        data class OpenSubMode(val subMode: String, val header: String, val warning: String? = null) : ParsedConfigAction
        data class ApplyConfig(val canonicalCmd: String, val isNo: Boolean, val targetMode: String, val targetHeader: String?) : ParsedConfigAction
        data class Error(val message: String) : ParsedConfigAction
    }

    private fun runConfigCommand(
        d: PtNetDevice,
        curSession: Session,
        rawLine: String,
        rawTokens: List<String>
    ): String {
        val parsed = parseAndValidateConfigCommand(d, curSession, rawLine, rawTokens)
        return when (parsed) {
            is ParsedConfigAction.Error -> parsed.message
            is ParsedConfigAction.OpenSubMode -> {
                if (parsed.header !in d.config) {
                    update(d.copy(config = insert(d.config, parsed.header)))
                }
                sessions[d.name] = Session(parsed.subMode, parsed.header)
                log.add(Entry(d.name, parsed.header, parsed.header))
                parsed.warning.orEmpty()
            }
            is ParsedConfigAction.ApplyConfig -> {
                val cfg = d.config.toMutableList()
                val hdr = parsed.targetHeader
                val from = if (hdr == null) 0 else cfg.indexOf(hdr) + 1
                if (hdr != null && from <= 0) {
                    return "% Internal mode header \"$hdr\" not found. Re-enter with e.g. interface/router command."
                }
                var to = from
                if (hdr == null) to = cfg.size else while (to < cfg.size && cfg[to].startsWith(" ")) to++
                val pad = if (hdr == null) "" else " "

                val body = if (parsed.isNo) parsed.canonicalCmd.removePrefix("no ").trim() else parsed.canonicalCmd
                if (parsed.isNo) {
                    val bodyHead = noRemovalPrefix(body)
                    val passiveTarget = if (body.startsWith("passive-interface ", ignoreCase = true)) {
                        body.substringAfter(" ").trim().takeIf { !it.equals("default", ignoreCase = true) }
                            ?.let { ifName(it) ?: it.lowercase() }
                    } else null
                    val hit = (from until to).filter {
                        val l = cfg[it].trim()
                        (hdr != null || !cfg[it].startsWith(" ")) && (
                            l == body ||
                                l.startsWith("$body ") ||
                                (bodyHead != null && l.startsWith("$bodyHead ")) ||
                                (passiveTarget != null && l.startsWith("passive-interface ", ignoreCase = true) && run {
                                    val arg = l.substringAfter(" ").trim()
                                    !arg.equals("default", ignoreCase = true) && (ifName(arg) ?: arg.lowercase()) == passiveTarget
                                })
                            )
                    }
                    val toRemove = linkedSetOf<Int>()
                    for (idx in hit) {
                        toRemove.add(idx)
                        if (hdr == null) {
                            val hTrim = cfg[idx].trim()
                            val isBlockHeader = hTrim.startsWith("interface ") ||
                                hTrim.startsWith("router ") ||
                                hTrim.startsWith("vlan ") ||
                                hTrim.startsWith("line ") ||
                                hTrim.startsWith("ip dhcp pool ") ||
                                hTrim.startsWith("ip access-list ") ||
                                hTrim.startsWith("policy-map ") ||
                                hTrim.startsWith("class-map ")
                            if (isBlockHeader) {
                                var j = idx + 1
                                while (j < cfg.size && (cfg[j].startsWith(" ") || cfg[j].startsWith("\t"))) {
                                    toRemove.add(j)
                                    j++
                                }
                            }
                        }
                    }
                    for (i in toRemove.sortedDescending()) cfg.removeAt(i)
                    // IOS stores these "no" forms explicitly
                    if (hit.isEmpty() && body != "shutdown" && !body.startsWith("passive-interface")) {
                        cfg.add(to, pad + parsed.canonicalCmd)
                    }
                } else {
                    val single = if (
                        body.startsWith("switchport trunk allowed vlan add ") ||
                        body.startsWith("switchport trunk allowed vlan remove ")
                    ) {
                        null
                    } else {
                        SINGLE.firstOrNull { body == it || body.startsWith("$it ") }
                    }
                    val oldAllowedIdx = if (
                        body.startsWith("switchport trunk allowed vlan add ") ||
                        body.startsWith("switchport trunk allowed vlan remove ")
                    ) {
                        (from until to).firstOrNull { cfg[it].trim().startsWith("switchport trunk allowed vlan ") }
                    } else null
                    val old = (from until to).firstOrNull {
                        val l = cfg[it].trim()
                        (hdr != null || !cfg[it].startsWith(" ")) &&
                            (l == body ||
                                l == "no $body" ||
                                (single != null && l.startsWith("$single ")) ||
                                (body.startsWith("ip address") && l == "no ip address"))
                    }
                    when {
                        oldAllowedIdx != null -> {
                            val merged = mergeAllowedVlanLine(cfg[oldAllowedIdx].trim(), body)
                            if (merged != null) cfg[oldAllowedIdx] = pad + merged else cfg.add(to, pad + body)
                        }
                        old != null -> cfg[old] = pad + body
                        hdr == null -> {
                            val c = insert(cfg, body)
                            cfg.clear()
                            cfg.addAll(c)
                        }
                        else -> cfg.add(to, pad + body)
                    }
                }

                var next = d.copy(config = cfg)
                if (body.startsWith("ip address")) {
                    val a = cfg.map { it.trim().split(Regex("\\s+")) }
                        .firstOrNull { it.size >= 4 && it[0] == "ip" && it[1] == "address" }
                    next = next.copy(ip = a?.get(2), mask = a?.get(3))
                }
                update(next)
                sessions[d.name] = Session(parsed.targetMode, parsed.targetHeader)
                log.add(Entry(d.name, parsed.targetHeader, parsed.canonicalCmd))
                if (parsed.targetMode == "config-vlan") {
                    "Note: VLAN names aren't saved to the .pka/.pkt binary file. Use Copy commands to keep them."
                } else {
                    ""
                }
            }
        }
    }

    private fun noRemovalPrefix(body: String): String? = when {
        body == "ip address" -> "ip address"
        body == "switchport mode" -> "switchport mode"
        body == "switchport access vlan" -> "switchport access vlan"
        body == "switchport trunk native vlan" -> "switchport trunk native vlan"
        body == "switchport trunk allowed vlan" -> "switchport trunk allowed vlan"
        body == "ip nat" -> "ip nat"
        body == "description" -> "description"
        body == "ip default-gateway" -> "ip default-gateway"
        body == "enable secret" -> "enable secret"
        else -> null
    }

    private fun parseAndValidateConfigCommand(
        d: PtNetDevice,
        s: Session,
        rawLine: String,
        rawTokens: List<String>
    ): ParsedConfigAction {
        val isNo = rawTokens[0].equals("no", ignoreCase = true)
        if (isNo && rawTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: no <command> (e.g. no shutdown, no ip address)")
        }
        val bodyTokens = if (isNo) rawTokens.drop(1) else rawTokens
        val tokenOffset = if (isNo) 1 else 0

        // Handle explicit `configure terminal` accidentally typed while already inside config mode
        if (!isNo && bodyTokens[0].equals("configure", ignoreCase = true)) {
            return ParsedConfigAction.Error(
                caretError(rawLine, 0, "Already inside (${s.mode})# configuration mode. Type \"end\" or \"exit\" to leave.")
            )
        }

        // Check whether first word matches a top-level command OR a sub-mode command
        val subAllowed = SUB[s.mode].orEmpty()
        val activeFirstWords = (TOP_FIRST_WORDS + subAllowed).distinct()

        val firstResolved = resolveKeyword(bodyTokens[0], activeFirstWords)
        val firstWord = when (firstResolved) {
            is MatchResult.Matched -> firstResolved.value
            is MatchResult.Ambiguous -> {
                return ParsedConfigAction.Error(
                    caretError(
                        rawLine, tokenOffset,
                        "% Ambiguous command \"${bodyTokens[0]}\" (matches: ${firstResolved.options.joinToString(", ")})"
                    )
                )
            }
            MatchResult.None -> {
                val otherSubModes = SUB.entries.filter { it.key != s.mode && bodyTokens[0].lowercase() in it.value }
                if (otherSubModes.isNotEmpty()) {
                    return ParsedConfigAction.Error(
                        caretError(
                            rawLine, tokenOffset,
                            "Command \"${bodyTokens[0]}\" is valid in (${otherSubModes.first().key})#, not (${s.mode})#."
                        )
                    )
                }
                val sug = bestSuggestion(bodyTokens[0], activeFirstWords)
                val msg = if (sug != null) {
                    "Unknown or misspelled command \"${bodyTokens[0]}\". Did you mean \"$sug\"?"
                } else {
                    "Unknown command \"${bodyTokens[0]}\" in (${s.mode})# mode. Type ? for help."
                }
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset, msg))
            }
        }

        // Check if command belongs to global config (`TOP_FIRST_WORDS`) vs current sub-mode (`subAllowed`)
        val isSubCmd = firstWord in subAllowed
        val isTopCmd = firstWord in TOP_FIRST_WORDS
        if (!isSubCmd && !isTopCmd) {
            return ParsedConfigAction.Error(
                caretError(rawLine, tokenOffset, "Command \"$firstWord\" is not valid in (${s.mode})# mode.")
            )
        }
        // Ambiguity when `ip` or `no` or `router` differs between global config and current submode:
        val targetMode: String
        val targetHeader: String?
        if (firstWord == "ip") {
            // Disambiguate global `ip ...` vs interface `ip ...`
            val ifIp = setOf("address", "access-group", "nat", "helper-address", "ospf")
            val globalIp = setOf("route", "routing", "default-gateway", "access-list", "dhcp", "nat")
            if (bodyTokens.size < 2) {
                val hint = if (s.mode == "config-if") "address | access-group | nat | helper-address | ospf | route"
                else "route | routing | default-gateway | access-list | dhcp | nat"
                return ParsedConfigAction.Error("% Incomplete command. Usage: ip <$hint>")
            }
            val combinedIpSubs = (if (s.mode == "config-if") (ifIp + globalIp) else globalIp).distinct().sorted()
            val subMatch = resolveKeyword(bodyTokens[1], combinedIpSubs)
            val ipSub = when (subMatch) {
                is MatchResult.Matched -> subMatch.value
                is MatchResult.Ambiguous -> return ParsedConfigAction.Error(
                    caretError(rawLine, tokenOffset + 1, "% Ambiguous \"ip ${bodyTokens[1]}\" (matches: ${subMatch.options.joinToString(", ")})")
                )
                MatchResult.None -> {
                    val sug = bestSuggestion(bodyTokens[1], combinedIpSubs)
                    return ParsedConfigAction.Error(
                        caretError(
                            rawLine, tokenOffset + 1,
                            "Unknown or misspelled keyword \"${bodyTokens[1]}\" after \"ip\"." +
                                (sug?.let { " Did you mean \"ip $it\"?" } ?: " Expected: ${combinedIpSubs.joinToString(", ")}")
                        )
                    )
                }
            }
            // Note: `ip nat` exists in both config-if (`ip nat inside|outside`) and global (`ip nat inside source ...` / `ip nat pool ...`)
            val runAsIf = s.mode == "config-if" && (ipSub in ifIp) && !(ipSub == "nat" && bodyTokens.size > 3)
            if (!runAsIf && ipSub in ifIp && ipSub !in globalIp && s.mode != "config-if") {
                return ParsedConfigAction.Error(
                    caretError(rawLine, tokenOffset, "\"ip $ipSub\" must be entered inside an interface (e.g. \"interface g0/0\" first).")
                )
            }
            return validateIpCommand(d, s, rawLine, rawTokens, bodyTokens, tokenOffset, isNo, ipSub, runAsIf)
        }

        // Non-`ip` command: decide whether it runs in sub-mode or jumps back to global config
        if (isSubCmd) {
            targetMode = s.mode
            targetHeader = s.header
        } else {
            targetMode = "config"
            targetHeader = null
        }

        return when (firstWord) {
            "interface" -> validateInterfaceCmd(d, rawLine, bodyTokens, tokenOffset, isNo)
            "router" -> validateRouterCmd(rawLine, bodyTokens, tokenOffset, isNo)
            "vlan" -> validateVlanCmd(rawLine, bodyTokens, tokenOffset, isNo)
            "line" -> validateLineCmd(rawLine, bodyTokens, tokenOffset, isNo)
            "hostname" -> {
                if (isNo) {
                    if (bodyTokens.size > 1) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unexpected argument."))
                    ParsedConfigAction.ApplyConfig("no hostname", true, "config", null)
                } else {
                    if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: hostname <name>")
                    if (bodyTokens.size > 2) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Hostname cannot contain spaces."))
                    ParsedConfigAction.ApplyConfig("hostname ${bodyTokens[1]}", false, "config", null)
                }
            }
            "shutdown" -> {
                if (bodyTokens.size > 1) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unexpected argument \"${bodyTokens[1]}\"."))
                }
                val cmd = if (isNo) "no shutdown" else "shutdown"
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "description" -> {
                if (isNo) {
                    if (bodyTokens.size > 1) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unexpected argument."))
                    ParsedConfigAction.ApplyConfig("no description", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: description <text>")
                    val text = rawLine.trim().let { l ->
                        val afterVerb = l.split(Regex("\\s+"), limit = 2).getOrNull(1).orEmpty()
                        afterVerb
                    }
                    ParsedConfigAction.ApplyConfig("description $text", false, targetMode, targetHeader)
                }
            }
            "switchport" -> validateSwitchportCmd(rawLine, bodyTokens, tokenOffset, isNo, targetMode, targetHeader)
            "encapsulation" -> validateEncapsulationCmd(d, s, rawLine, bodyTokens, tokenOffset, isNo, targetMode, targetHeader)
            "clock" -> validateNumericSubCmd(rawLine, bodyTokens, tokenOffset, isNo, "clock", "rate", 1200..4_000_000, targetMode, targetHeader)
            "bandwidth" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no bandwidth", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: bandwidth <kbps>")
                    val bw = bodyTokens[1].toIntOrNull()
                        ?: return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Invalid bandwidth \"${bodyTokens[1]}\". Expected positive integer (kbps)."))
                    if (bw <= 0 || bodyTokens.size > 2) {
                        val idx = if (bw <= 0) tokenOffset + 1 else tokenOffset + 2
                        return ParsedConfigAction.Error(caretError(rawLine, idx, "Invalid bandwidth parameter."))
                    }
                    ParsedConfigAction.ApplyConfig("bandwidth $bw", false, targetMode, targetHeader)
                }
            }
            "network" -> validateNetworkCmd(s, rawLine, bodyTokens, tokenOffset, isNo, targetMode, targetHeader)
            "passive-interface" -> validatePassiveInterfaceCmd(rawLine, bodyTokens, tokenOffset, isNo, targetMode, targetHeader)
            "default-information" -> {
                if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: default-information originate")
                val m = resolveKeyword(bodyTokens[1], listOf("originate"))
                if (m !is MatchResult.Matched || bodyTokens.size > 2) {
                    val idx = if (m !is MatchResult.Matched) tokenOffset + 1 else tokenOffset + 2
                    val sug = if (m !is MatchResult.Matched) bestSuggestion(bodyTokens[1], listOf("originate")) else null
                    return ParsedConfigAction.Error(caretError(rawLine, idx, "Expected: default-information originate" + (sug?.let { " (did you mean \"$it\"?)" } ?: "")))
                }
                val cmd = if (isNo) "no default-information originate" else "default-information originate"
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "router-id" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no router-id", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: router-id <A.B.C.D>")
                    if (!isValidIpv4(bodyTokens[1]) || bodyTokens.size > 2) {
                        val idx = if (!isValidIpv4(bodyTokens[1])) tokenOffset + 1 else tokenOffset + 2
                        return ParsedConfigAction.Error(caretError(rawLine, idx, "Invalid router-id. Expected IPv4 address (e.g. 1.1.1.1)."))
                    }
                    ParsedConfigAction.ApplyConfig("router-id ${bodyTokens[1]}", false, targetMode, targetHeader)
                }
            }
            "auto-summary" -> {
                if (bodyTokens.size > 1) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unexpected argument."))
                val cmd = if (isNo) "no auto-summary" else "auto-summary"
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "redistribute" -> {
                if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: redistribute <connected|static|ospf|eigrp|rip ...>")
                val protos = listOf("connected", "static", "ospf", "eigrp", "rip")
                val pm = resolveKeyword(bodyTokens[1], protos)
                if (pm !is MatchResult.Matched) {
                    val sug = bestSuggestion(bodyTokens[1], protos)
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unknown protocol \"${bodyTokens[1]}\"." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                }
                val rest = listOf(pm.value) + bodyTokens.drop(2)
                val cmd = (if (isNo) "no " else "") + "redistribute " + rest.joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "version" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no version", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 2 || bodyTokens[1] !in setOf("1", "2") || bodyTokens.size > 2) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Expected: version 1 or version 2"))
                    }
                    ParsedConfigAction.ApplyConfig("version ${bodyTokens[1]}", false, targetMode, targetHeader)
                }
            }
            "default-router", "dns-server" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no $firstWord", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command. Usage: $firstWord <IP>")
                    for (i in 1 until bodyTokens.size) {
                        if (!isValidIpv4(bodyTokens[i])) {
                            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + i, "Invalid IPv4 address \"${bodyTokens[i]}\"."))
                        }
                    }
                    ParsedConfigAction.ApplyConfig("$firstWord ${bodyTokens.drop(1).joinToString(" ")}", false, targetMode, targetHeader)
                }
            }
            "domain-name" -> {
                if (isNo) ParsedConfigAction.ApplyConfig("no domain-name", true, targetMode, targetHeader)
                else if (bodyTokens.size != 2) ParsedConfigAction.Error("% Usage: domain-name <name>")
                else ParsedConfigAction.ApplyConfig("domain-name ${bodyTokens[1]}", false, targetMode, targetHeader)
            }
            "password" -> {
                if (isNo) ParsedConfigAction.ApplyConfig("no password", true, targetMode, targetHeader)
                else if (bodyTokens.size < 2) ParsedConfigAction.Error("% Incomplete command. Usage: password <secret>")
                else ParsedConfigAction.ApplyConfig("password ${bodyTokens.drop(1).joinToString(" ")}", false, targetMode, targetHeader)
            }
            "login" -> {
                if (bodyTokens.size > 2 || (bodyTokens.size == 2 && !bodyTokens[1].equals("local", true))) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Expected: login or login local"))
                }
                val cmd = (if (isNo) "no " else "") + listOfNotNull("login", bodyTokens.getOrNull(1)?.lowercase()).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "transport" -> {
                if (bodyTokens.size < 3 || !bodyTokens[1].equals("input", true)) {
                    return ParsedConfigAction.Error("% Usage: transport input <all|none|ssh|telnet>")
                }
                val valid = setOf("all", "none", "ssh", "telnet")
                for (i in 2 until bodyTokens.size) {
                    if (bodyTokens[i].lowercase() !in valid) {
                        val sug = bestSuggestion(bodyTokens[i], valid)
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + i, "Unknown transport \"${bodyTokens[i]}\"." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                    }
                }
                val cmd = (if (isNo) "no " else "") + "transport input " + bodyTokens.drop(2).joinToString(" ") { it.lowercase() }
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "name" -> {
                if (isNo) ParsedConfigAction.ApplyConfig("no name", true, targetMode, targetHeader)
                else if (bodyTokens.size < 2) ParsedConfigAction.Error("% Incomplete command. Usage: name <vlan-name>")
                else ParsedConfigAction.ApplyConfig("name ${bodyTokens.drop(1).joinToString(" ")}", false, targetMode, targetHeader)
            }
            "permit", "deny", "remark" -> {
                if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete ACL entry.")
                val cmd = (if (isNo) "no " else "") + firstWord + " " + bodyTokens.drop(1).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "access-list" -> {
                if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: access-list <1-199> <permit|deny> ...")
                val num = bodyTokens[1].toIntOrNull()
                if (num == null || num !in 1..2699) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Invalid access-list number \"${bodyTokens[1]}\". Expected 1-199."))
                }
                val act = resolveKeyword(bodyTokens[2], listOf("permit", "deny", "remark"))
                if (act !is MatchResult.Matched) {
                    val sug = bestSuggestion(bodyTokens[2], listOf("permit", "deny", "remark"))
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected permit or deny." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                }
                val cmd = (if (isNo) "no " else "") + "access-list $num ${act.value} " + bodyTokens.drop(3).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
            }
            "enable" -> {
                if (bodyTokens.size < 2 || resolveKeyword(bodyTokens[1], listOf("secret", "password")) !is MatchResult.Matched) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Usage: enable secret <password>"))
                }
                if (!isNo && bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: enable secret <password>")
                val kw = (resolveKeyword(bodyTokens[1], listOf("secret", "password")) as MatchResult.Matched).value
                val cmd = (if (isNo) "no " else "") + "enable $kw " + bodyTokens.drop(2).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd.trim(), isNo, "config", null)
            }
            "service", "banner" -> {
                if (bodyTokens.size < 2) return ParsedConfigAction.Error("% Incomplete command.")
                val cmd = (if (isNo) "no " else "") + firstWord + " " + bodyTokens.drop(1).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
            }
            else -> ParsedConfigAction.Error(caretError(rawLine, tokenOffset, "Unsupported command \"$firstWord\"."))
        }
    }

    private fun validateInterfaceCmd(
        d: PtNetDevice,
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean
    ): ParsedConfigAction {
        if (bodyTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: interface <type><number> (e.g. g0/0, fa0/1, vlan 10)")
        }
        val rawIf = if (bodyTokens.size >= 3 && bodyTokens[1].all { it.isLetter() || it == '-' } && bodyTokens[2].firstOrNull()?.isDigit() == true) {
            if (bodyTokens.size > 3) {
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Unexpected extra argument \"${bodyTokens[3]}\"."))
            }
            bodyTokens[1] + bodyTokens[2]
        } else {
            if (bodyTokens.size > 2) {
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unexpected extra argument \"${bodyTokens[2]}\"."))
            }
            bodyTokens[1]
        }
        val n = ifName(rawIf)
            ?: return ParsedConfigAction.Error(
                caretError(
                    rawLine, tokenOffset + 1,
                    "Invalid interface \"$rawIf\". Supported: GigabitEthernet (g0/0), FastEthernet (fa0/1), Serial (s0/0/0), Vlan (vl10), Loopback (lo0)."
                )
            )
        val header = "interface $n"
        if (isNo) {
            return ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
        }
        val virtual = listOf("Vlan", "Loopback", "Port-channel", "Tunnel").any { n.startsWith(it) }
        val linkedPort = (d.type == "Router" || d.type == "Switch") && net.links.any {
            (it.a == d.name && ifName(it.aPort) == n) || (it.b == d.name && ifName(it.bPort) == n)
        }
        val parent = "interface ${n.substringBefore('.')}"
        if (header !in d.config && !virtual && !linkedPort && !('.' in n && parent in d.config)) {
            return ParsedConfigAction.Error("% No such physical interface \"$n\" on ${d.name}.")
        }
        return ParsedConfigAction.OpenSubMode("config-if", header)
    }

    private fun validateRouterCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean
    ): ParsedConfigAction {
        if (bodyTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: router ospf <1-65535> | router eigrp <1-65535> | router rip")
        }
        val protos = listOf("ospf", "eigrp", "rip")
        val p = when (val m = resolveKeyword(bodyTokens[1], protos)) {
            is MatchResult.Matched -> m.value
            is MatchResult.Ambiguous -> return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "% Ambiguous protocol."))
            MatchResult.None -> {
                val sug = bestSuggestion(bodyTokens[1], protos)
                return ParsedConfigAction.Error(
                    caretError(
                        rawLine, tokenOffset + 1,
                        "Unknown routing protocol \"${bodyTokens[1]}\"." +
                            (sug?.let { " Did you mean \"$it\"?" } ?: " Supported: ospf, eigrp, rip")
                    )
                )
            }
        }
        val header = when (p) {
            "rip" -> {
                if (bodyTokens.size > 2) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "\"router rip\" does not take a process ID."))
                }
                "router rip"
            }
            "ospf", "eigrp" -> {
                if (bodyTokens.size < 3) {
                    return ParsedConfigAction.Error("% Incomplete command. Usage: router $p <1-65535>")
                }
                val id = bodyTokens[2].toIntOrNull()
                if (id == null || id !in 1..65535) {
                    return ParsedConfigAction.Error(
                        caretError(rawLine, tokenOffset + 2, "Invalid $p process/AS number \"${bodyTokens[2]}\". Must be 1-65535.")
                    )
                }
                if (bodyTokens.size > 3) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Unexpected extra argument \"${bodyTokens[3]}\"."))
                }
                "router $p $id"
            }
            else -> return ParsedConfigAction.Error("Unsupported routing protocol.")
        }
        return if (isNo) {
            ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
        } else {
            ParsedConfigAction.OpenSubMode("config-router", header)
        }
    }

    private fun validateVlanCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean
    ): ParsedConfigAction {
        if (bodyTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: vlan <1-4094>")
        }
        val id = bodyTokens[1].toIntOrNull()
        if (id == null || id !in 1..4094) {
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Invalid VLAN ID \"${bodyTokens[1]}\". Must be 1-4094."))
        }
        if (bodyTokens.size > 2) {
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unexpected extra argument \"${bodyTokens[2]}\"."))
        }
        val header = "vlan $id"
        return if (isNo) {
            ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
        } else {
            ParsedConfigAction.OpenSubMode("config-vlan", header)
        }
    }

    private fun validateLineCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean
    ): ParsedConfigAction {
        if (bodyTokens.size < 3) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: line console 0 | line vty 0 4")
        }
        val lineTypes = listOf("console", "vty", "aux")
        val lt = when (val m = resolveKeyword(bodyTokens[1], lineTypes)) {
            is MatchResult.Matched -> m.value
            else -> {
                val sug = bestSuggestion(bodyTokens[1], lineTypes)
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unknown line type \"${bodyTokens[1]}\"." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
            }
        }
        for (i in 2 until bodyTokens.size) {
            if (bodyTokens[i].toIntOrNull() == null) {
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + i, "Expected line number, got \"${bodyTokens[i]}\"."))
            }
        }
        val header = "line $lt " + bodyTokens.drop(2).joinToString(" ")
        return if (isNo) {
            ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
        } else {
            ParsedConfigAction.OpenSubMode("config-line", header)
        }
    }

    private fun validateIpCommand(
        d: PtNetDevice,
        s: Session,
        rawLine: String,
        rawTokens: List<String>,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        ipSub: String,
        runAsIf: Boolean
    ): ParsedConfigAction {
        val targetMode = if (runAsIf) s.mode else "config"
        val targetHeader = if (runAsIf) s.header else null
        return when (ipSub) {
            "address" -> {
                if (isNo) {
                    if (bodyTokens.size > 2) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Usage: no ip address"))
                    ParsedConfigAction.ApplyConfig("no ip address", true, targetMode, targetHeader)
                } else if (bodyTokens.size == 3 && bodyTokens[2].equals("dhcp", true)) {
                    ParsedConfigAction.ApplyConfig("ip address dhcp", false, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 4) {
                        return ParsedConfigAction.Error("% Incomplete command. Usage: ip address <IP> <SUBNET_MASK> or ip address dhcp")
                    }
                    if (!isValidIpv4(bodyTokens[2])) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Invalid IPv4 address \"${bodyTokens[2]}\"."))
                    }
                    if (!isValidSubnetMask(bodyTokens[3])) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Bad subnet mask \"${bodyTokens[3]}\" (must be a contiguous IPv4 mask like 255.255.255.0)."))
                    }
                    if (bodyTokens.size > 4) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "Unexpected extra argument \"${bodyTokens[4]}\"."))
                    }
                    ParsedConfigAction.ApplyConfig("ip address ${bodyTokens[2]} ${bodyTokens[3]}", false, targetMode, targetHeader)
                }
            }
            "routing" -> {
                if (bodyTokens.size > 2) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unexpected extra argument \"${bodyTokens[2]}\"."))
                val cmd = if (isNo) "no ip routing" else "ip routing"
                ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
            }
            "default-gateway" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no ip default-gateway", true, "config", null)
                } else {
                    if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: ip default-gateway <IP>")
                    if (!isValidIpv4(bodyTokens[2]) || bodyTokens.size > 3) {
                        val idx = if (!isValidIpv4(bodyTokens[2])) tokenOffset + 2 else tokenOffset + 3
                        return ParsedConfigAction.Error(caretError(rawLine, idx, "Invalid gateway IPv4 address."))
                    }
                    ParsedConfigAction.ApplyConfig("ip default-gateway ${bodyTokens[2]}", false, "config", null)
                }
            }
            "route" -> {
                if (bodyTokens.size < 5) {
                    return ParsedConfigAction.Error("% Incomplete command. Usage: ip route <prefix> <mask> <next-hop IP or exit-interface> [distance]")
                }
                if (!isValidIpv4(bodyTokens[2])) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Invalid destination network \"${bodyTokens[2]}\"."))
                }
                if (!isValidSubnetMask(bodyTokens[3])) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Bad subnet mask \"${bodyTokens[3]}\"."))
                }
                val hopTokens = mutableListOf<String>()
                var nextIdx = 4
                val fourth = bodyTokens[4]
                if (isValidIpv4(fourth)) {
                    hopTokens.add(fourth)
                    nextIdx = 5
                } else {
                    val exitIf = ifName(fourth)
                        ?: return ParsedConfigAction.Error(
                            caretError(rawLine, tokenOffset + 4, "Invalid next-hop IP or exit interface \"$fourth\".")
                        )
                    hopTokens.add(exitIf)
                    nextIdx = 5
                    if (nextIdx < bodyTokens.size && isValidIpv4(bodyTokens[nextIdx])) {
                        hopTokens.add(bodyTokens[nextIdx])
                        nextIdx++
                    }
                }
                if (nextIdx < bodyTokens.size) {
                    val ad = bodyTokens[nextIdx].toIntOrNull()
                    if (ad == null || ad !in 1..255) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + nextIdx, "Invalid administrative distance \"${bodyTokens[nextIdx]}\" (1-255)."))
                    }
                    hopTokens.add(ad.toString())
                    nextIdx++
                }
                if (nextIdx < bodyTokens.size) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + nextIdx, "Unexpected extra argument \"${bodyTokens[nextIdx]}\"."))
                }
                val cmd = (if (isNo) "no " else "") + "ip route ${bodyTokens[2]} ${bodyTokens[3]} ${hopTokens.joinToString(" ")}"
                ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
            }
            "access-group" -> {
                if (bodyTokens.size < 4) return ParsedConfigAction.Error("% Incomplete command. Usage: ip access-group <acl-name-or-number> <in|out>")
                val dir = bodyTokens[3].lowercase()
                if (dir != "in" && dir != "out") {
                    val sug = bestSuggestion(bodyTokens[3], listOf("in", "out"))
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Expected \"in\" or \"out\"." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                }
                if (bodyTokens.size > 4) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "Unexpected extra argument."))
                val cmd = (if (isNo) "no " else "") + "ip access-group ${bodyTokens[2]} $dir"
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "helper-address" -> {
                if (isNo && bodyTokens.size == 2) {
                    ParsedConfigAction.ApplyConfig("no ip helper-address", true, targetMode, targetHeader)
                } else if (bodyTokens.size != 3 || !isValidIpv4(bodyTokens[2])) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected valid IPv4 helper address."))
                } else {
                    val cmd = (if (isNo) "no " else "") + "ip helper-address ${bodyTokens[2]}"
                    ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
                }
            }
            "ospf" -> {
                if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: ip ospf <cost|hello-interval|dead-interval|priority> <value>")
                val cmd = (if (isNo) "no " else "") + "ip ospf " + bodyTokens.drop(2).joinToString(" ")
                ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
            }
            "nat" -> {
                if (runAsIf) {
                    val dir = bodyTokens.getOrNull(2)?.lowercase()
                    if (dir != "inside" && dir != "outside" || bodyTokens.size > 3) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected: ip nat inside or ip nat outside"))
                    }
                    val cmd = (if (isNo) "no " else "") + "ip nat $dir"
                    ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 4) return ParsedConfigAction.Error("% Incomplete NAT command.")
                    val sub = resolveKeyword(bodyTokens[2], listOf("inside", "pool"))
                    if (sub !is MatchResult.Matched) {
                        val sug = bestSuggestion(bodyTokens[2], listOf("inside", "pool"))
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected 'inside' or 'pool'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                    }
                    val cmd = (if (isNo) "no " else "") + "ip nat " + bodyTokens.drop(2).joinToString(" ")
                    ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
                }
            }
            "dhcp" -> {
                if (bodyTokens.size < 4) return ParsedConfigAction.Error("% Incomplete command. Usage: ip dhcp pool <name> | ip dhcp excluded-address <ip>")
                val sub = when (val m = resolveKeyword(bodyTokens[2], listOf("pool", "excluded-address"))) {
                    is MatchResult.Matched -> m.value
                    else -> {
                        val sug = bestSuggestion(bodyTokens[2], listOf("pool", "excluded-address"))
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected 'pool' or 'excluded-address'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                    }
                }
                if (sub == "pool") {
                    if (bodyTokens.size > 4) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "Pool name cannot contain spaces."))
                    val header = "ip dhcp pool ${bodyTokens[3]}"
                    if (isNo) ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
                    else ParsedConfigAction.OpenSubMode("dhcp-config", header)
                } else {
                    for (i in 3 until bodyTokens.size) {
                        if (!isValidIpv4(bodyTokens[i])) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + i, "Invalid IPv4 address \"${bodyTokens[i]}\"."))
                    }
                    val cmd = (if (isNo) "no " else "") + "ip dhcp excluded-address " + bodyTokens.drop(3).joinToString(" ")
                    ParsedConfigAction.ApplyConfig(cmd, isNo, "config", null)
                }
            }
            "access-list" -> {
                if (bodyTokens.size < 4) return ParsedConfigAction.Error("% Incomplete command. Usage: ip access-list <standard|extended> <name>")
                val kinds = listOf("standard", "extended")
                val k = when (val m = resolveKeyword(bodyTokens[2], kinds)) {
                    is MatchResult.Matched -> m.value
                    else -> {
                        val sug = bestSuggestion(bodyTokens[2], kinds)
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected 'standard' or 'extended'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                    }
                }
                if (bodyTokens.size > 4) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "ACL name cannot contain spaces."))
                val header = "ip access-list $k ${bodyTokens[3]}"
                if (isNo) ParsedConfigAction.ApplyConfig("no $header", true, "config", null)
                else ParsedConfigAction.OpenSubMode("config-nacl", header)
            }
            else -> ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Unknown \"ip\" subcommand."))
        }
    }

    private fun validateSwitchportCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        targetMode: String,
        targetHeader: String?
    ): ParsedConfigAction {
        if (isNo && bodyTokens.size == 1) {
            return ParsedConfigAction.ApplyConfig("no switchport", true, targetMode, targetHeader)
        }
        val subOpts = listOf("mode", "access", "voice", "trunk", "nonegotiate")
        val sub = when (val m = resolveKeyword(bodyTokens[1], subOpts)) {
            is MatchResult.Matched -> m.value
            is MatchResult.Ambiguous -> return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "% Ambiguous: ${m.options.joinToString(", ")}"))
            MatchResult.None -> {
                val sug = bestSuggestion(bodyTokens[1], subOpts)
                return ParsedConfigAction.Error(
                    caretError(rawLine, tokenOffset + 1, "Unknown switchport keyword \"${bodyTokens[1]}\"." + (sug?.let { " Did you mean \"$it\"?" } ?: ""))
                )
            }
        }
        return when (sub) {
            "nonegotiate" -> {
                if (bodyTokens.size > 2) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unexpected extra argument."))
                ParsedConfigAction.ApplyConfig((if (isNo) "no " else "") + "switchport nonegotiate", isNo, targetMode, targetHeader)
            }
            "mode" -> {
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no switchport mode", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: switchport mode <access|trunk>")
                    val modes = listOf("access", "trunk", "dynamic")
                    val modeMatch = resolveKeyword(bodyTokens[2], modes)
                    val modeVal = when (modeMatch) {
                        is MatchResult.Matched -> modeMatch.value
                        is MatchResult.Ambiguous -> return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "% Ambiguous mode."))
                        MatchResult.None -> {
                            val sug = bestSuggestion(bodyTokens[2], modes)
                            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unknown switchport mode \"${bodyTokens[2]}\"." + (sug?.let { " Did you mean \"$it\"?" } ?: " Expected: access or trunk")))
                        }
                    }
                    if (modeVal == "dynamic") {
                        val dyn = bodyTokens.getOrNull(3)?.let { resolveKeyword(it, listOf("auto", "desirable")) }
                        if (dyn !is MatchResult.Matched || bodyTokens.size > 4) {
                            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Expected: dynamic auto or dynamic desirable"))
                        }
                        ParsedConfigAction.ApplyConfig("switchport mode dynamic ${dyn.value}", false, targetMode, targetHeader)
                    } else {
                        if (bodyTokens.size > 3) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Unexpected argument \"${bodyTokens[3]}\"."))
                        ParsedConfigAction.ApplyConfig("switchport mode $modeVal", false, targetMode, targetHeader)
                    }
                }
            }
            "access", "voice" -> {
                if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: switchport $sub vlan <1-4094>")
                val kw = resolveKeyword(bodyTokens[2], listOf("vlan"))
                if (kw !is MatchResult.Matched) {
                    val sug = bestSuggestion(bodyTokens[2], listOf("vlan"))
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected 'vlan'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                }
                if (isNo) {
                    ParsedConfigAction.ApplyConfig("no switchport $sub vlan", true, targetMode, targetHeader)
                } else {
                    if (bodyTokens.size < 4) return ParsedConfigAction.Error("% Incomplete command. Usage: switchport $sub vlan <1-4094>")
                    val vlanId = bodyTokens[3].toIntOrNull()
                    if (vlanId == null || vlanId !in 1..4094) {
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Invalid VLAN ID \"${bodyTokens[3]}\". Must be 1-4094."))
                    }
                    if (bodyTokens.size > 4) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "Unexpected extra argument."))
                    ParsedConfigAction.ApplyConfig("switchport $sub vlan $vlanId", false, targetMode, targetHeader)
                }
            }
            "trunk" -> {
                if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: switchport trunk <native|allowed> vlan ...")
                val tOpts = listOf("native", "allowed")
                val tk = when (val m = resolveKeyword(bodyTokens[2], tOpts)) {
                    is MatchResult.Matched -> m.value
                    else -> {
                        val sug = bestSuggestion(bodyTokens[2], tOpts)
                        return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Expected 'native' or 'allowed'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
                    }
                }
                if (bodyTokens.size < 4 || resolveKeyword(bodyTokens[3], listOf("vlan")) !is MatchResult.Matched) {
                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Expected 'vlan' after '$tk'."))
                }
                if (tk == "native") {
                    if (isNo) {
                        ParsedConfigAction.ApplyConfig("no switchport trunk native vlan", true, targetMode, targetHeader)
                    } else {
                        if (bodyTokens.size < 5) return ParsedConfigAction.Error("% Incomplete command. Usage: switchport trunk native vlan <1-4094>")
                        val vid = bodyTokens[4].toIntOrNull()
                        if (vid == null || vid !in 1..4094 || bodyTokens.size > 5) {
                            val idx = if (vid == null || vid !in 1..4094) tokenOffset + 4 else tokenOffset + 5
                            return ParsedConfigAction.Error(caretError(rawLine, idx, "Invalid native VLAN ID. Must be 1-4094."))
                        }
                        ParsedConfigAction.ApplyConfig("switchport trunk native vlan $vid", false, targetMode, targetHeader)
                    }
                } else {
                    if (isNo && bodyTokens.size == 4) {
                        return ParsedConfigAction.ApplyConfig("no switchport trunk allowed vlan", true, targetMode, targetHeader)
                    }
                    if (bodyTokens.size < 5) {
                        return ParsedConfigAction.Error("% Incomplete command. Usage: switchport trunk allowed vlan <all|none|add ...|remove ...|10,20>")
                    }
                    val opOrSpec = bodyTokens[4]
                    val ops = listOf("all", "none", "add", "remove", "except")
                    val opMatch = resolveKeyword(opOrSpec, ops)
                    val specResult = when (opMatch) {
                        is MatchResult.Matched -> when (opMatch.value) {
                            "all", "none" -> {
                                if (bodyTokens.size > 5) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 5, "Unexpected argument after '${opMatch.value}'."))
                                opMatch.value
                            }
                            else -> {
                                if (bodyTokens.size < 6) return ParsedConfigAction.Error("% Incomplete command. Expected VLAN list after '${opMatch.value}'.")
                                val rawList = bodyTokens.drop(5).joinToString("")
                                if (!isValidVlanSpec(rawList)) {
                                    return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 5, "Invalid VLAN list \"$rawList\". Use 1-4094 (e.g. 10,20 or 10-20)."))
                                }
                                "${opMatch.value} $rawList"
                            }
                        }
                        else -> {
                            val rawList = bodyTokens.drop(4).joinToString("")
                            if (!isValidVlanSpec(rawList)) {
                                val sug = bestSuggestion(opOrSpec, ops)
                                return ParsedConfigAction.Error(
                                    caretError(
                                        rawLine, tokenOffset + 4,
                                        "Invalid VLAN spec \"$rawList\"." + (sug?.let { " Did you mean \"$it\"?" } ?: " Use all, none, add, remove, or VLAN numbers (1-4094).")
                                    )
                                )
                            }
                            rawList
                        }
                    }
                    val cmd = (if (isNo) "no " else "") + "switchport trunk allowed vlan $specResult"
                    ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
                }
            }
            else -> ParsedConfigAction.Error("Invalid switchport option.")
        }
    }

    private fun validateEncapsulationCmd(
        d: PtNetDevice,
        s: Session,
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        targetMode: String,
        targetHeader: String?
    ): ParsedConfigAction {
        if (isNo) {
            return ParsedConfigAction.ApplyConfig("no encapsulation dot1Q", true, targetMode, targetHeader)
        }
        if (bodyTokens.size < 3) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: encapsulation dot1Q <1-4094> [native]")
        }
        val dot = resolveKeyword(bodyTokens[1], listOf("dot1Q"))
        if (dot !is MatchResult.Matched) {
            val sug = bestSuggestion(bodyTokens[1], listOf("dot1Q"))
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Expected 'dot1Q'." + (sug?.let { " Did you mean \"dot1Q\"?" } ?: "")))
        }
        val vid = bodyTokens[2].toIntOrNull()
        if (vid == null || vid !in 1..4094) {
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Invalid VLAN ID \"${bodyTokens[2]}\". Must be 1-4094."))
        }
        val hasNative = if (bodyTokens.size >= 4) {
            val nat = resolveKeyword(bodyTokens[3], listOf("native"))
            if (nat !is MatchResult.Matched || bodyTokens.size > 4) {
                val idx = if (nat !is MatchResult.Matched) tokenOffset + 3 else tokenOffset + 4
                return ParsedConfigAction.Error(caretError(rawLine, idx, "Expected optional 'native'."))
            }
            true
        } else false
        if (targetHeader != null && '.' !in targetHeader) {
            return ParsedConfigAction.Error("% Subinterface required for dot1Q encapsulation (e.g. interface Gi0/0.$vid).")
        }
        val cmd = "encapsulation dot1Q $vid" + if (hasNative) " native" else ""
        return ParsedConfigAction.ApplyConfig(cmd, false, targetMode, targetHeader)
    }

    private fun validateNumericSubCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        verb: String,
        subVerb: String,
        range: IntRange,
        targetMode: String,
        targetHeader: String?
    ): ParsedConfigAction {
        if (bodyTokens.size < 2 || resolveKeyword(bodyTokens[1], listOf(subVerb)) !is MatchResult.Matched) {
            val sug = bodyTokens.getOrNull(1)?.let { bestSuggestion(it, listOf(subVerb)) }
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Expected '$subVerb'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
        }
        if (isNo) return ParsedConfigAction.ApplyConfig("no $verb $subVerb", true, targetMode, targetHeader)
        if (bodyTokens.size < 3) return ParsedConfigAction.Error("% Incomplete command. Usage: $verb $subVerb <${range.first}-${range.last}>")
        val v = bodyTokens[2].toIntOrNull()
        if (v == null || v !in range || bodyTokens.size > 3) {
            val idx = if (v == null || v !in range) tokenOffset + 2 else tokenOffset + 3
            return ParsedConfigAction.Error(caretError(rawLine, idx, "Invalid value. Expected ${range.first}-${range.last}."))
        }
        return ParsedConfigAction.ApplyConfig("$verb $subVerb $v", false, targetMode, targetHeader)
    }

    private fun validateNetworkCmd(
        s: Session,
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        targetMode: String,
        targetHeader: String?
    ): ParsedConfigAction {
        if (bodyTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: network <A.B.C.D> [mask/wildcard] [area <id>]")
        }
        if (!isValidIpv4(bodyTokens[1])) {
            return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 1, "Invalid IPv4 network address \"${bodyTokens[1]}\"."))
        }
        if (s.mode == "dhcp-config") {
            val mask = bodyTokens.getOrNull(2)
            if (mask == null || !isValidSubnetMask(mask) || bodyTokens.size > 3) {
                val idx = if (mask == null || !isValidSubnetMask(mask)) tokenOffset + 2 else tokenOffset + 3
                return ParsedConfigAction.Error(caretError(rawLine, idx.coerceAtMost(rawTokensLength(rawLine)), "Expected valid IPv4 subnet mask."))
            }
            val cmd = (if (isNo) "no " else "") + "network ${bodyTokens[1]} $mask"
            return ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
        }
        // router config mode (rip / eigrp / ospf)
        val header = targetHeader.orEmpty()
        val parts = mutableListOf(bodyTokens[1])
        if (bodyTokens.size >= 3) {
            if (!isValidIpv4(bodyTokens[2])) {
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Invalid wildcard/mask \"${bodyTokens[2]}\"."))
            }
            parts.add(bodyTokens[2])
        }
        if (bodyTokens.size >= 4) {
            if (resolveKeyword(bodyTokens[3], listOf("area")) !is MatchResult.Matched) {
                val sug = bestSuggestion(bodyTokens[3], listOf("area"))
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Expected 'area'." + (sug?.let { " Did you mean \"$it\"?" } ?: "")))
            }
            if (bodyTokens.size < 5) return ParsedConfigAction.Error("% Incomplete command. Expected OSPF area ID.")
            val areaId = bodyTokens[4]
            if (areaId.toIntOrNull() == null && !isValidIpv4(areaId)) {
                return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 4, "Invalid OSPF area ID \"$areaId\"."))
            }
            if (bodyTokens.size > 5) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 5, "Unexpected extra argument."))
            parts.add("area")
            parts.add(areaId)
        } else if (header.startsWith("router ospf") && !isNo) {
            return ParsedConfigAction.Error("% Incomplete OSPF command. Usage: network <ip> <wildcard> area <area-id>")
        }
        val cmd = (if (isNo) "no " else "") + "network " + parts.joinToString(" ")
        return ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
    }

    private fun rawTokensLength(rawLine: String): Int =
        (rawLine.trim().split(Regex("\\s+")).size - 1).coerceAtLeast(0)

    private fun validatePassiveInterfaceCmd(
        rawLine: String,
        bodyTokens: List<String>,
        tokenOffset: Int,
        isNo: Boolean,
        targetMode: String,
        targetHeader: String?
    ): ParsedConfigAction {
        if (bodyTokens.size < 2) {
            return ParsedConfigAction.Error("% Incomplete command. Usage: passive-interface <interface|default>")
        }
        val rawArg = if (bodyTokens.size >= 3 && bodyTokens[1].all { it.isLetter() } && bodyTokens[2].firstOrNull()?.isDigit() == true) {
            if (bodyTokens.size > 3) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 3, "Unexpected extra argument."))
            bodyTokens[1] + bodyTokens[2]
        } else {
            if (bodyTokens.size > 2) return ParsedConfigAction.Error(caretError(rawLine, tokenOffset + 2, "Unexpected extra argument."))
            bodyTokens[1]
        }
        val arg = if (rawArg.equals("default", true)) {
            "default"
        } else {
            ifName(rawArg) ?: return ParsedConfigAction.Error(
                caretError(rawLine, tokenOffset + 1, "Invalid interface \"$rawArg\". Expected 'default' or interface like GigabitEthernet0/0.")
            )
        }
        val cmd = (if (isNo) "no " else "") + "passive-interface $arg"
        return ParsedConfigAction.ApplyConfig(cmd, isNo, targetMode, targetHeader)
    }

    private fun host(d: PtNetDevice, rawLine: String): String {
        val t = rawLine.split(Regex("\\s+"))
        val hostVerbs = listOf("ipconfig", "ping", "power")
        val cmd = when (val m = resolveKeyword(t[0], hostVerbs)) {
            is MatchResult.Matched -> m.value
            is MatchResult.Ambiguous -> return caretError(rawLine, 0, "% Ambiguous command \"${t[0]}\".")
            MatchResult.None -> {
                val sug = bestSuggestion(t[0], hostVerbs)
                return caretError(
                    rawLine, 0,
                    "Unknown or misspelled command \"${t[0]}\"." +
                        (sug?.let { " Did you mean \"$it\"?" } ?: " Commands: ipconfig | ipconfig <IP> <MASK> [GATEWAY] | ping <TARGET>")
                )
            }
        }
        if (cmd == "power") {
            return when {
                isPowerOnCmd(t) -> if (!writeMode) READ_ONLY else {
                    if (d.power) "${d.name} is already powered on." else {
                        update(d.copy(power = true))
                        log.add(Entry(d.name, null, "power on"))
                        "Powered on ${d.name}."
                    }
                }
                isPowerOffCmd(t) -> if (!writeMode) READ_ONLY else {
                    update(d.copy(power = false))
                    log.add(Entry(d.name, null, "power off"))
                    "Powered off ${d.name}."
                }
                else -> caretError(rawLine, 1, "Usage: power on | power off")
            }
        }
        if (!d.power) {
            return "% Device ${d.name} is powered off. Type 'power on' (in Read/Write mode) to turn it on."
        }
        return when (cmd) {
            "ping" -> handlePingCmd(d, rawLine, t)
            "ipconfig" -> when {
                t.size == 1 || (t.size == 2 && t[1].equals("/all", true)) ->
                    "IP Address : ${d.ip ?: "Not configured"}\nSubnet Mask: ${d.mask ?: "Not configured"}\nGateway    : ${d.gw ?: "Not configured"}\nDHCP       : ${if (d.dhcp) "enabled" else "disabled"}"
                t.size == 2 && (t[1].equals("dhcp", true) || t[1].equals("/dhcp", true)) -> {
                    if (!writeMode) return READ_ONLY
                    update(d.copy(dhcp = true))
                    log.add(Entry(d.name, null, "ipconfig dhcp"))
                    "Enabled DHCP on ${d.name}."
                }
                t.size == 2 -> "% Incomplete command. Usage: ipconfig <IP> <MASK> [GATEWAY] | ipconfig dhcp"
                t.size > 4 -> caretError(rawLine, 4, "Too many arguments. Usage: ipconfig <IP> <MASK> [GATEWAY]")
                else -> {
                    if (!writeMode) return READ_ONLY
                    if (!isValidIpv4(t[1])) return caretError(rawLine, 1, "Invalid IPv4 address \"${t[1]}\".")
                    if (!isValidSubnetMask(t[2])) return caretError(rawLine, 2, "Bad subnet mask \"${t[2]}\".")
                    val rawGw = t.getOrNull(3)
                    val clearGw = rawGw != null && (rawGw.equals("none", ignoreCase = true) || rawGw == "0.0.0.0")
                    if (rawGw != null && !clearGw && !isValidIpv4(rawGw)) {
                        return caretError(rawLine, 3, "Invalid gateway IPv4 address \"$rawGw\".")
                    }
                    val nextGw = if (clearGw) null else (rawGw ?: d.gw)
                    update(d.copy(ip = t[1], mask = t[2], gw = nextGw, dhcp = false))
                    log.add(Entry(d.name, null, t.joinToString(" ")))
                    "Updated ${d.name}: IP ${t[1]}, Mask ${t[2]}, Gateway ${nextGw ?: "none"}."
                }
            }
            else -> HOST_HELP
        }
    }

    private fun isPowerOnCmd(tokens: List<String>): Boolean =
        tokens.size == 2 && tokens[0].equals("power", true) && tokens[1].equals("on", true)

    private fun isPowerOffCmd(tokens: List<String>): Boolean =
        tokens.size == 2 && tokens[0].equals("power", true) && tokens[1].equals("off", true)

    private fun ifName(text: String): String? {
        val m = Regex("^([A-Za-z-]+)\\s*(\\d+(?:/\\d+)*(?:\\.\\d+)?)$").find(text.trim()) ?: return null
        val type = TYPES.firstOrNull { it.startsWith(m.groupValues[1], true) } ?: return null
        return type + m.groupValues[2]
    }

    private fun insert(cfg: List<String>, line: String): List<String> {
        val end = cfg.indexOfLast { it == "end" }.let { if (it < 0) cfg.size else it }
        return cfg.toMutableList().apply { add(end, line) }
    }

    private fun mergeAllowedVlanLine(existing: String, deltaCmd: String): String? {
        val prefix = "switchport trunk allowed vlan "
        val curSpec = existing.removePrefix(prefix).trim()
        if (curSpec.equals("all", true) || curSpec.startsWith("add ", true) || curSpec.startsWith("remove ", true) || curSpec.startsWith("except ", true)) {
            return null
        }
        fun expand(spec: String): MutableSet<Int> {
            val out = mutableSetOf<Int>()
            for (tok in spec.split(',')) {
                val parts = tok.trim().split('-').mapNotNull { it.trim().toIntOrNull() }
                if (parts.size == 1) out.add(parts[0])
                else if (parts.size >= 2) for (v in minOf(parts[0], parts[1])..maxOf(parts[0], parts[1])) out.add(v)
            }
            return out
        }
        val set = if (curSpec.equals("none", true)) mutableSetOf() else expand(curSpec)
        val deltaSpec = deltaCmd.removePrefix(prefix).trim()
        when {
            deltaSpec.startsWith("add ", true) -> set.addAll(expand(deltaSpec.substring(4)))
            deltaSpec.startsWith("remove ", true) -> set.removeAll(expand(deltaSpec.substring(7)))
            else -> return null
        }
        if (set.isEmpty()) return "${prefix}none"
        val sorted = set.sorted()
        val tokens = mutableListOf<String>()
        var start = sorted.first()
        var prev = start
        for (v in sorted.drop(1)) {
            if (v == prev + 1) prev = v
            else {
                tokens.add(if (start == prev) "$start" else "$start-$prev")
                start = v
                prev = v
            }
        }
        tokens.add(if (start == prev) "$start" else "$start-$prev")
        return prefix + tokens.joinToString(",")
    }

    fun blocks(d: PtNetDevice, prefix: String): List<Pair<String, List<String>>> =
        d.config.indices.filter { d.config[it].startsWith(prefix) }.map { i ->
            d.config[i] to d.config.drop(i + 1).takeWhile { it.startsWith(" ") }.map { it.trim() }
        }

    private fun ping(from: String, to: String): String {
        val r = PingEngine.ping(net, from, to, bestEffort = true)
        return if (r.ok == true) "!!!!!  Success (${r.path.joinToString(" -> ")})" else ".....  ${r.what}\n${r.why}\n${r.how}"
    }

    /** Runs config commands for Auto Fix, keeping the user's current mode and write setting. */
    fun fix(name: String, commands: List<String>) {
        val saved = sessions[name]
        val mode = writeMode
        writeMode = true
        if (isHost(device(name))) commands.forEach { run(name, it) }
        else {
            sessions[name] = Session("config")
            commands.forEach { run(name, it) }
        }
        writeMode = mode
        if (saved == null) sessions.remove(name) else sessions[name] = saved
    }

    /** Connects two device ports in memory for Auto Fix cabling repairs. */
    fun addLink(a: String, aPort: String, b: String, bPort: String): Boolean {
        if (a == b) return false
        if (net.devices.none { it.name == a } || net.devices.none { it.name == b }) return false
        val dup = net.links.any { l ->
            (l.a == a && l.b == b && l.aPort.equals(aPort, true) && l.bPort.equals(bPort, true)) ||
                (l.a == b && l.b == a && l.aPort.equals(bPort, true) && l.bPort.equals(aPort, true))
        }
        if (dup) return false
        val portBusy = net.links.any { l ->
            val isWireless = aPort.contains("wireless", true) || bPort.contains("wireless", true)
            if (isWireless) false
            else (l.a == a && l.aPort.equals(aPort, true)) ||
                (l.b == a && l.bPort.equals(aPort, true)) ||
                (l.a == b && l.aPort.equals(bPort, true)) ||
                (l.b == b && l.bPort.equals(bPort, true))
        }
        if (portBusy) return false
        net = net.copy(links = net.links + PtNetLink(a, aPort, b, bPort))
        log.add(Entry(a, null, "! cable $a $aPort <-> $b $bPort"))
        return true
    }

    private sealed interface MatchResult {
        data class Matched(val value: String) : MatchResult
        data class Ambiguous(val options: List<String>) : MatchResult
        data object None : MatchResult
    }

    private fun resolveKeyword(token: String, candidates: List<String>): MatchResult {
        val lower = token.lowercase()
        val exact = candidates.firstOrNull { it.equals(lower, ignoreCase = true) }
        if (exact != null) return MatchResult.Matched(exact)
        val prefixed = candidates.filter { it.lowercase().startsWith(lower) }
        return when (prefixed.size) {
            1 -> MatchResult.Matched(prefixed[0])
            0 -> MatchResult.None
            else -> MatchResult.Ambiguous(prefixed)
        }
    }

    private fun caretError(rawLine: String, tokenIdx: Int, detail: String): String {
        val trimmed = rawLine.trim()
        val spans = Regex("\\S+").findAll(trimmed).toList()
        val col = spans.getOrNull(tokenIdx)?.range?.first ?: trimmed.length
        val marker = " ".repeat(col.coerceAtLeast(0)) + "^"
        return buildString {
            appendLine("% Invalid input detected at '^' marker.")
            appendLine("  $trimmed")
            appendLine("  $marker")
            append(detail)
        }
    }

    private fun editDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[n]
    }

    private fun bestSuggestion(token: String, candidates: Collection<String>): String? {
        val lower = token.lowercase()
        if (lower.isEmpty() || candidates.isEmpty()) return null
        val maxDist = when {
            lower.length <= 3 -> 1
            lower.length <= 7 -> 2
            else -> 3
        }
        return candidates
            .distinct()
            .map { it to editDistance(lower, it.lowercase()) }
            .filter { (_, dist) -> dist in 1..maxDist }
            .minByOrNull { (_, dist) -> dist }
            ?.first
    }

    private fun isValidIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            val v = p.toIntOrNull() ?: return@all false
            v in 0..255
        }
    }

    private fun isValidSubnetMask(mask: String): Boolean {
        if (!isValidIpv4(mask)) return false
        val num = mask.split('.').fold(0L) { acc, part -> (acc shl 8) or part.toLong() } and 0xFFFFFFFFL
        if (num == 0L) return true // 0.0.0.0 allowed for default route
        val inv = (num xor 0xFFFFFFFFL) and 0xFFFFFFFFL
        // Contiguous 1-bits followed by 0-bits iff (inv + 1) is a power of two
        return (inv and (inv + 1L)) == 0L
    }

    private fun isValidVlanSpec(spec: String): Boolean {
        if (spec.isBlank()) return false
        val tokens = spec.split(',')
        return tokens.all { tok ->
            val trimmed = tok.trim()
            if ('-' in trimmed) {
                val b = trimmed.split('-')
                if (b.size != 2) return@all false
                val s = b[0].toIntOrNull() ?: return@all false
                val e = b[1].toIntOrNull() ?: return@all false
                s in 1..4094 && e in 1..4094 && s <= e
            } else {
                val v = trimmed.toIntOrNull() ?: return@all false
                v in 1..4094
            }
        }
    }

    private fun iosHelp(mode: String, write: Boolean): String = buildString {
        appendLine(if (write) "Mode: $mode (Read / Write)" else "Mode: $mode (Read-Only)")
        when (mode) {
            ">" -> append("Commands: enable, show running-config, show ip interface brief, show vlan brief, ping <target>, exit")
            "#" -> append("Commands: configure terminal, show running-config, show startup-config, show ip interface brief, show ip route, show vlan brief, ping <target>, write memory, copy running-config startup-config, disable")
            "config" -> append("Global commands: interface <if>, router ospf|eigrp|rip, vlan <id>, hostname <name>, ip route ..., ip routing, ip default-gateway <ip>, access-list ..., do <exec>, exit, end")
            "config-if" -> append("Interface commands: ip address <ip> <mask>, no shutdown, shutdown, switchport mode access|trunk, switchport access vlan <id>, switchport trunk native|allowed vlan ..., encapsulation dot1Q <id>, description <text>, do <exec>, exit, end")
            "config-router" -> append("Router commands: network <ip> [mask] [area <id>], passive-interface <if|default>, router-id <ip>, default-information originate, auto-summary, version 1|2, do <exec>, exit, end")
            "config-vlan" -> append("VLAN commands: name <vlan-name>, do <exec>, exit, end")
            "config-line" -> append("Line commands: password <pw>, login [local], transport input all|none|ssh|telnet, do <exec>, exit, end")
            "dhcp-config" -> append("DHCP commands: network <ip> <mask>, default-router <ip>, dns-server <ip>, domain-name <name>, do <exec>, exit, end")
            "config-nacl" -> append("ACL commands: permit ..., deny ..., remark ..., do <exec>, exit, end")
            else -> append("Commands: exit, end")
        }
    }

    companion object {
        private var last: Pair<PtDocument, PtCli>? = null

        /** Keeps edits when the dialog is closed and reopened. */
        fun forDoc(doc: PtDocument): PtCli =
            last?.takeIf { it.first === doc }?.second ?: PtCli(PingEngine.toNet(doc)).also { last = doc to it }

        private const val READ_ONLY = "% Read-only mode is active. Turn on the Read / Write toggle switch to configure commands."
        private const val HOST_HELP = "Host commands: ipconfig | ipconfig /all | ipconfig <IP> <MASK> [GATEWAY] | ping <TARGET> | power on|off"
        private val TYPES = listOf(
            "GigabitEthernet", "FastEthernet", "Serial", "Vlan", "Loopback",
            "Port-channel", "TenGigabitEthernet", "Ethernet", "Management", "Tunnel"
        )
        private val EXEC_VERBS = listOf("enable", "disable", "exit", "configure", "show", "ping", "write", "copy")
        private val USER_EXEC_VERBS = listOf("enable", "exit", "show", "ping")
        private val PRIV_EXEC_VERBS = EXEC_VERBS
        private val DO_EXEC_VERBS = listOf("show", "ping", "write", "copy")
        private val PRIV_ONLY_VERBS = listOf("configure", "write", "copy", "disable")

        private val TOP_FIRST_WORDS = listOf(
            "interface", "router", "line", "vlan", "hostname", "access-list",
            "ip", "enable", "service", "banner"
        )
        private val TOP_VERBS = TOP_FIRST_WORDS
        private val SUB = mapOf(
            "config" to emptySet(),
            "config-if" to setOf("ip", "shutdown", "description", "switchport", "encapsulation", "clock", "bandwidth"),
            "config-router" to setOf("network", "passive-interface", "default-information", "router-id", "redistribute", "auto-summary", "version"),
            "config-line" to setOf("password", "login", "transport"),
            "config-vlan" to setOf("name"),
            "dhcp-config" to setOf("network", "default-router", "dns-server", "domain-name"),
            "config-nacl" to setOf("permit", "deny", "remark")
        )
        private val SUB_ALL_VERBS = SUB.values.flatten().distinct()
        private val SINGLE = listOf(
            "ip address", "ip default-gateway", "ip ospf cost", "ip ospf hello-interval", "ip nat",
            "description", "switchport mode", "switchport access vlan", "switchport trunk native vlan",
            "switchport trunk allowed vlan", "encapsulation", "clock rate", "bandwidth", "hostname",
            "default-router", "dns-server", "domain-name", "password", "name", "transport input",
            "router-id", "enable secret", "banner motd", "version"
        )
    }
}
