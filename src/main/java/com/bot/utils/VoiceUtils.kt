package com.bot.utils

import com.bot.exceptions.InvalidInputException

class VoiceUtils {
    companion object {
        fun parseSeekPos(commandArgs: String) : Long {
            var input = commandArgs.trim()
            var neg = false
            if (input.isBlank()) {
                throw InvalidInputException("You need to provide somewhere to seek to. (e.g. 2:34:20 -> 2 hours, 34 mins, 20 secs)")
            }
            if (input.startsWith("-")) {
                neg = true
                input = input.substring(1).trim()
                if (input.isBlank()) {
                    throw InvalidInputException("Invalid seek time format. Use `HH:MM:SS`, `MM:SS`, or seconds (e.g. `1:30`).")
                }
            }
            val parts = input.split(":")
            if (parts.size > 3) {
                throw InvalidInputException("Input has more than 3 parts. Input can only have Hours/Mins/Sec like (2:34:20 -> 2 hours, 34 mins, 20 secs)")
            }
            var totalMilliseconds = 0L
            for ((pos, i) in parts.indices.reversed().withIndex()) {
                val value = parts[i].trim().toIntOrNull()
                    ?: throw InvalidInputException("Invalid seek time format. Use `HH:MM:SS`, `MM:SS`, or seconds (e.g. `1:30`).")
                if (value < 0) {
                    throw InvalidInputException("Invalid seek time format. Use `HH:MM:SS`, `MM:SS`, or seconds (e.g. `1:30`).")
                }
                val multiplier = when (pos) {
                    2 -> 3600000L // Hours
                    1 -> 60000L   // Minutes
                    0 -> 1000L    // Seconds
                    else -> throw InvalidInputException("Invalid seek time format. Use `HH:MM:SS`, `MM:SS`, or seconds (e.g. `1:30`).")
                }
                totalMilliseconds += value * multiplier
            }
            if (neg) {
                totalMilliseconds *= -1
            }
            return totalMilliseconds
        }
    }
}