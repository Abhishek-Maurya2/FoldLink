package com.foldlink.app.scrcpy

/**
 * Pure parsers and helpers for scrcpy Virtual Display discovery.
 */
object DexDisplayHelper {

    private val NEW_DISPLAY_LOG_REGEX = Regex("New display:.*\\(id=(\\d+)\\)")
    private val GET_DISPLAYS_ID_REGEX = Regex("(?:Display id\\s+|displayId\\s+|mDisplayId=)(\\d+)")
    private val SIZE_REGEX = Regex("(?:real|app|logical)\\s+(\\d+)\\s*x\\s*(\\d+)|(\\d+)\\s*x\\s*(\\d+)")

    /**
     * Parses scrcpy-server stdout line:
     * `[server] INFO: New display: 1920x1200/160 (id=7)` -> `7`
     */
    fun parseNewDisplayIdFromServerLog(line: String): Int? {
        val id = NEW_DISPLAY_LOG_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return id.takeIf { it > 0 }
    }

    /**
     * Parses `cmd display get-displays` or `dumpsys display` output to locate the active
     * scrcpy virtual display ID.
     *
     * Scoring preference when multiple virtual displays exist (e.g., DeX + single-app windows):
     * 1. Virtual display owned by scrcpy/shell whose dimensions match `expectedW x expectedH`
     *    (either orientation).
     * 2. Virtual display owned by scrcpy/shell with the highest display ID (most recently created).
     */
    fun parseScrcpyVirtualDisplayId(
        output: String,
        expectedW: Int,
        expectedH: Int,
        excludeIds: Set<Int> = emptySet()
    ): Int? {
        if (output.isBlank()) return null

        data class Candidate(val id: Int, val exactSize: Boolean, val scrcpyNamed: Boolean)

        val candidates = mutableListOf<Candidate>()
        // Split into display blocks or inspect line-by-line (cmd display get-displays is 1 line per display)
        val lines = output.lineSequence().toList()
        var currentBlockId: Int? = null
        val blockBuf = StringBuilder()

        fun evaluateChunk(chunk: String, explicitId: Int?) {
            val lower = chunk.lowercase()
            val isVirtual = lower.contains("type virtual") ||
                lower.contains("uniqueid \"virtual:") ||
                lower.contains("virtual:com.android.shell")
            if (!isVirtual) return

            val scrcpyNamed = lower.contains("scrcpy")
            val shellOwned = lower.contains("com.android.shell")
            if (!scrcpyNamed && !shellOwned) return

            val id = explicitId ?: GET_DISPLAYS_ID_REGEX.find(chunk)?.groupValues?.get(1)?.toIntOrNull() ?: return
            if (id <= 0 || id in excludeIds) return

            var exactSize = false
            if (expectedW > 0 && expectedH > 0) {
                for (m in SIZE_REGEX.findAll(chunk)) {
                    val w = (m.groupValues[1].ifEmpty { m.groupValues[3] }).toIntOrNull() ?: continue
                    val h = (m.groupValues[2].ifEmpty { m.groupValues[4] }).toIntOrNull() ?: continue
                    if ((w == expectedW && h == expectedH) || (w == expectedH && h == expectedW)) {
                        exactSize = true
                        break
                    }
                }
            }
            candidates.add(Candidate(id = id, exactSize = exactSize, scrcpyNamed = scrcpyNamed))
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Display id ", ignoreCase = true)) {
                if (blockBuf.isNotEmpty()) {
                    evaluateChunk(blockBuf.toString(), currentBlockId)
                    blockBuf.clear()
                }
                currentBlockId = GET_DISPLAYS_ID_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                blockBuf.append(trimmed).append('\n')
            } else if (trimmed.startsWith("mDisplayId=")) {
                if (blockBuf.isNotEmpty() && currentBlockId != null) {
                    evaluateChunk(blockBuf.toString(), currentBlockId)
                    blockBuf.clear()
                }
                currentBlockId = GET_DISPLAYS_ID_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                blockBuf.append(trimmed).append('\n')
            } else if (trimmed.startsWith("DisplayDeviceInfo{")) {
                if (blockBuf.contains("DisplayDeviceInfo{")) {
                    if (currentBlockId != null) {
                        evaluateChunk(blockBuf.toString(), currentBlockId)
                    }
                    blockBuf.clear()
                    currentBlockId = GET_DISPLAYS_ID_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                }
                blockBuf.append(trimmed).append('\n')
            } else {
                blockBuf.append(trimmed).append('\n')
            }
        }
        if (blockBuf.isNotEmpty()) {
            evaluateChunk(blockBuf.toString(), currentBlockId)
        }

        return candidates
            .sortedWith(
                compareByDescending<Candidate> { it.exactSize }
                    .thenByDescending { it.scrcpyNamed }
                    .thenByDescending { it.id }
            )
            .firstOrNull()
            ?.id
    }
}
