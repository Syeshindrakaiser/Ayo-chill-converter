package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.packettracer.PtCli

@Composable
fun PacketTracerCliPanel(
    cli: PtCli,
    onChanged: () -> Unit,
    modifier: Modifier = Modifier,
    lockedDevice: String? = null,
    writeMode: Boolean = cli.writeMode
) {
    var device by remember(cli, lockedDevice) {
        mutableStateOf(lockedDevice ?: cli.original.devices.firstOrNull()?.name.orEmpty())
    }
    var input by remember { mutableStateOf("") }
    var output by remember(cli, device) {
        mutableStateOf(
            "Offline CLI · $device (${if (writeMode) "Read / Write" else "Read-Only"})\nType ? for available commands.\n"
        )
    }
    if (device.isEmpty()) return

    val scroll = rememberScrollState()
    LaunchedEffect(output, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }

    val devObj = remember(cli, device, output) {
        cli.net.devices.firstOrNull { it.name == device }
    }
    val isHost = devObj?.type == "Pc" || devObj?.type == "Server"

    fun runLines(rawBlock: String) {
        val lines = rawBlock.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return
        val sb = StringBuilder(output)
        for (line in lines) {
            val prompt = cli.prompt(device)
            val reply = try {
                cli.run(device, line)
            } catch (e: Exception) {
                "% ${e.message ?: "Command error"}"
            }
            sb.append(prompt).append(' ').append(line).append('\n')
            if (reply.isNotEmpty()) {
                sb.append(reply).append('\n')
            }
        }
        output = sb.toString().takeLast(24000)
        onChanged()
    }

    fun send() {
        runLines(input)
        input = ""
    }

    val quickChips = remember(isHost, writeMode) {
        if (isHost) {
            listOf(
                "?" to true,
                "ipconfig" to true,
                "ipconfig /all" to true,
                "ping " to false,
                "ipconfig " to false
            )
        } else if (writeMode) {
            listOf(
                "?" to true,
                "enable" to true,
                "configure terminal" to true,
                "show ip int brief" to true,
                "show run" to true,
                "show ip route" to true,
                "show vlan brief" to true,
                "no shutdown" to true,
                "end" to true,
                "write memory" to true
            )
        } else {
            listOf(
                "?" to true,
                "enable" to true,
                "show ip int brief" to true,
                "show run" to true,
                "show startup-config" to true,
                "show ip route" to true,
                "show vlan brief" to true,
                "ping " to false
            )
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (lockedDevice == null) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                cli.original.devices.forEach { d ->
                    FilterChip(
                        selected = d.name == device,
                        onClick = { device = d.name },
                        label = { Text(d.name, fontSize = 12.sp) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
        }

        // Quick-tap command chips (useful on mobile keyboards)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            quickChips.forEach { (cmd, immediate) ->
                SuggestionChip(
                    onClick = {
                        if (immediate) {
                            runLines(cmd)
                        } else {
                            input = cmd
                        }
                    },
                    label = {
                        Text(
                            cmd.trim(),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }

        // Terminal output window
        Surface(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("pt_cli_output"),
            shape = RoundedCornerShape(6.dp),
            color = Color(0xFF0F172A),
            border = BorderStroke(1.dp, Color(0xFF334155))
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                SelectionContainer {
                    Text(
                        text = styleCliTranscript(output),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scroll)
                            .padding(start = 10.dp, end = 48.dp, top = 8.dp, bottom = 8.dp)
                    )
                }
                IconButton(
                    onClick = {
                        output = "Cleared. Type ? for available commands.\n"
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .testTag("pt_cli_clear_button")
                ) {
                    Icon(
                        Icons.Rounded.DeleteSweep,
                        contentDescription = "Clear terminal output",
                        tint = Color(0xFF94A3B8),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Command input row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                singleLine = false,
                maxLines = 4,
                placeholder = {
                    Text(
                        if (isHost) "ipconfig /all, ping <ip>, ..." else "enable, conf t, sh ip int br, ...",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                },
                prefix = {
                    Text(
                        text = cli.prompt(device) + " ",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1D4ED8)
                    )
                },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                ),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("pt_cli_input")
            )
            FilledTonalButton(
                onClick = { send() },
                enabled = input.isNotBlank(),
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("pt_cli_run_button")
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.Send,
                    contentDescription = "Run CLI command",
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text("Run", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun styleCliTranscript(text: String): AnnotatedString = buildAnnotatedString {
    val lines = text.split('\n')
    lines.forEachIndexed { idx, line ->
        val start = length
        append(line)
        val end = length
        val trimmed = line.trimStart()
        val style = when {
            trimmed.startsWith("%") || trimmed.startsWith("^") || line.trimEnd() == "^" || trimmed.startsWith(".....") ->
                SpanStyle(color = Color(0xFFFCA5A5), fontWeight = FontWeight.Medium)
            line.contains("Did you mean", ignoreCase = true) || trimmed.startsWith("Note:") || trimmed.startsWith("Unknown") || trimmed.startsWith("Invalid") || trimmed.startsWith("Bad ") ->
                SpanStyle(color = Color(0xFFFCD34D))
            trimmed.startsWith("!!!!!") || trimmed.startsWith("[OK]") || trimmed.startsWith("Powered ") || trimmed.startsWith("Updated ") ->
                SpanStyle(color = Color(0xFF86EFAC), fontWeight = FontWeight.Medium)
            trimmed.startsWith("Mode:") || trimmed.startsWith("Offline CLI") ->
                SpanStyle(color = Color(0xFF93C5FD), fontWeight = FontWeight.SemiBold)
            Regex("^\\S+(?:\\([^)]+\\))?[>#]\\s+.+$").matches(trimmed) || trimmed.startsWith("C:\\>") ->
                SpanStyle(color = Color(0xFF38BDF8), fontWeight = FontWeight.SemiBold)
            else ->
                SpanStyle(color = Color(0xFFE2E8F0))
        }
        if (end > start) {
            addStyle(style, start, end)
        }
        if (idx < lines.lastIndex) append('\n')
    }
}
