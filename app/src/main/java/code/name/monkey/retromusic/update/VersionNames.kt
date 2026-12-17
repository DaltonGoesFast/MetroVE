/*
 * Copyright (c) 2026 MetroVE contributors.
 *
 * Licensed under the GNU General Public License v3
 *
 * This is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 */
package code.name.monkey.retromusic.update

/**
 * Compares MetroVE version names such as `6.1.5`, `v6.1.5`, and `6.1.5 DEBUG`.
 * Numeric parts are compared in order, so 6.1.10 is newer than 6.1.9.
 */
internal object VersionNames {
    fun parse(raw: String?): List<Long>? {
        if (raw.isNullOrBlank()) return null
        var text = raw.trim()
        if (text.length > 1 && (text[0] == 'v' || text[0] == 'V') && text[1].isDigit()) {
            text = text.substring(1).trim()
        }
        text = text.substringBefore(' ').substringBefore('-').substringBefore('+')
        if (text.isEmpty()) return null
        val parts = text.split('.')
        val numbers = ArrayList<Long>(parts.size)
        for (part in parts) {
            if (part.isEmpty() || part.any { !it.isDigit() }) return null
            val value = part.toLongOrNull() ?: return null
            numbers.add(value)
        }
        return numbers
    }

    /** Drops a leading v and any suffix, keeping the numeric core (`6.1.5`). */
    fun core(raw: String?): String? {
        val numbers = parse(raw) ?: return null
        return numbers.joinToString(".")
    }

    /**
     * Positive when [remote] is newer, zero when equal, negative when older.
     * Null when either side is not a version.
     */
    fun compare(installed: String?, remote: String?): Int? {
        val left = parse(installed) ?: return null
        val right = parse(remote) ?: return null
        val count = maxOf(left.size, right.size)
        for (index in 0 until count) {
            val installedPart = left.getOrElse(index) { 0L }
            val remotePart = right.getOrElse(index) { 0L }
            if (installedPart == remotePart) continue
            return if (remotePart > installedPart) 1 else -1
        }
        return 0
    }

    fun isNewer(installed: String?, remote: String?): Boolean {
        val compared = compare(installed, remote)
        return compared != null && compared > 0
    }
}
