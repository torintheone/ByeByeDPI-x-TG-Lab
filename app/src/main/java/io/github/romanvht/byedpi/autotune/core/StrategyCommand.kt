package io.github.romanvht.byedpi.autotune.core

/**
 * One option of the bundled ciadpi engine. [key] is always the short form.
 * [value] is null for options without an argument.
 */
data class Arg(val key: Char, val value: String? = null) {
    val token: String get() = "-$key${value.orEmpty()}"
}

/** Options between two `-A`. [trigger] is the `-A` value that opens the group, null for the first one. */
data class Group(val trigger: String?, val args: List<Arg>) {
    fun hostValues(): List<String> = args.filter { it.key == 'H' }.map { it.value.orEmpty() }
}

/**
 * Structured command. Order, repeats and offset signs are kept as written: in ciadpi the
 * sequence of `-s`/`-d`/`-f` operations is meaningful, so arguments are never sorted.
 */
data class Strategy(val groups: List<Group>) {
    val args: List<Arg>
        get() = groups.flatMap { group ->
            listOfNotNull(group.trigger?.let { Arg('A', it) }) + group.args
        }

    val tokens: List<String> get() = args.map { it.token }
    val complexity: Int get() = args.size

    fun render(): String = tokens.joinToString(" ", transform = CommandSyntax::quote)
}

sealed interface ParseResult {
    data class Ok(val strategy: Strategy, val endpoint: List<Arg>) : ParseResult
    data class Unsupported(val problem: Problem, val detail: String) : ParseResult
}

enum class Problem {
    EMPTY,
    /** Option exists in the engine, but cannot be changed or split safely. */
    UNSUPPORTED_OPTION,
    UNKNOWN_OPTION,
    BAD_VALUE,
    /** Reads or writes a file by path. */
    FILE_ACCESS,
    /** A word that is not an option. */
    STRAY_TEXT,
    TOO_MANY_GROUPS,
}

object CommandSyntax {
    const val MAX_GROUPS = 24

    private val longOptions = mapOf(
        "daemon" to 'D', "pidfile" to 'w', "no-domain" to 'N', "no-ipv6" to 'X', "no-udp" to 'U',
        "help" to 'h', "version" to 'v', "ip" to 'i', "port" to 'p', "transparent" to 'E',
        "conn-ip" to 'I', "buf-size" to 'b', "max-conn" to 'c', "debug" to 'x', "tfo" to 'F',
        "auto" to 'A', "auto-mode" to 'L', "cache-ttl" to 'u', "timeout" to 'T', "copy" to 'B',
        "cache-file" to 'y', "proto" to 'K', "hosts" to 'H', "pf" to 'V', "round" to 'R',
        "split" to 's', "disorder" to 'd', "oob" to 'o', "disoob" to 'q', "fake" to 'f',
        "md5sig" to 'S', "fake-sni" to 'n', "ttl" to 't', "fake-data" to 'l', "fake-offset" to 'O',
        "fake-tls-mod" to 'Q', "oob-data" to 'e', "mod-http" to 'M', "tlsrec" to 'r',
        "tlsminor" to 'm', "udp-fake" to 'a', "def-ttl" to 'g', "wait-send" to 'Z',
        "await-int" to 'W', "drop-sack" to 'Y', "protect-path" to 'P', "ipset" to 'j',
        "connect-to" to 'C', "quic" to 'J', "reply-timeout" to 'G', "comment" to '#', "cache-merge" to '/',
    )
    private const val FLAGS = "DNXUhvEFSZY"
    private val known = longOptions.values.toSet()

    /** Daemon mode, traffic redirection, option copying: outside of what a search may touch. */
    private const val REFUSED = "DhvEBP"
    private const val FILES = "wy"

    /** Options that act on the whole engine and not on the group they are written in. */
    const val GLOBAL = "NXUIbcxFTg/WZ"

    private val offset = Regex("""[+-]?\d{1,5}(:[1-9]\d{0,3}(:\d{1,4})?)?(\+[shn][a-z]{0,2})?""")
    private val ADDRESS = Regex("""tcp://(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):443""")
    private val number = Regex("""\d{1,9}""")
    private val range = Regex("""[1-9]\d{0,8}(-[1-9]\d{0,8})?""")

    fun quote(token: String): String {
        if (token.isNotEmpty() && token.none { it.isWhitespace() || it == '"' || it == '\'' }) return token
        if ('"' !in token) return "\"$token\""
        if ('\'' !in token) return "'$token'"
        return "\"" + token.replace("\"", "\\\"") + "\""
    }

    fun parse(command: String, split: (String) -> List<String>): ParseResult = parse(split(command))

    fun parse(tokens: List<String>): ParseResult {
        val args = mutableListOf<Arg>()
        var index = 0
        fun fail(problem: Problem, detail: String) = ParseResult.Unsupported(problem, detail)

        while (index < tokens.size) {
            val token = tokens[index++]
            if (token.startsWith("--") && token.length > 2) {
                val name = token.drop(2).substringBefore('=')
                val matches = if (name in longOptions) listOf(name) else longOptions.keys.filter { it.startsWith(name) }
                val key = longOptions[matches.singleOrNull()] ?: return fail(Problem.UNKNOWN_OPTION, token)
                when {
                    key in FLAGS -> {
                        if ('=' in token) return fail(Problem.BAD_VALUE, token)
                        args += Arg(key)
                    }
                    '=' in token -> args += Arg(key, token.substringAfter('='))
                    else -> args += Arg(key, tokens.getOrNull(index++) ?: return fail(Problem.BAD_VALUE, token))
                }
            } else if (token.startsWith("-") && token.length > 1 && token != "--") {
                var position = 1
                while (position < token.length) {
                    val key = token[position++]
                    if (key !in known) return fail(Problem.UNKNOWN_OPTION, "-$key")
                    if (key in FLAGS) {
                        args += Arg(key)
                        continue
                    }
                    val value = token.substring(position).ifEmpty {
                        tokens.getOrNull(index++) ?: return fail(Problem.BAD_VALUE, "-$key")
                    }
                    args += Arg(key, value)
                    break
                }
            } else {
                return fail(Problem.STRAY_TEXT, token)
            }
        }

        val endpoint = args.filter { it.key in "ip" }
        val rest = args.filter { it.key !in "ip" }
        if (rest.isEmpty()) return fail(Problem.EMPTY, "")
        for (arg in rest) {
            if (arg.key in REFUSED) return fail(Problem.UNSUPPORTED_OPTION, "-${arg.key}")
            if (arg.key in FILES) return fail(Problem.FILE_ACCESS, "-${arg.key}")
            if (arg.key in "Hjl" && !arg.value.orEmpty().startsWith(":")) {
                return fail(Problem.FILE_ACCESS, arg.token)
            }
            if (arg.key == 'C' && !isValid(arg)) return fail(Problem.UNSUPPORTED_OPTION, "-C")
            if (!isValid(arg)) return fail(Problem.BAD_VALUE, arg.token)
        }

        val groups = mutableListOf<Group>()
        var trigger: String? = null
        var current = mutableListOf<Arg>()
        for (arg in rest) {
            if (arg.key == 'A') {
                groups += Group(trigger, current)
                trigger = arg.value
                current = mutableListOf()
            } else {
                current += arg
            }
        }
        groups += Group(trigger, current)
        // Only our own form: another server for YouTube. Anything else would redirect foreign traffic.
        groups.firstOrNull { group -> group.args.any { it.key == 'C' } && !isYoutubeOnly(group) }
            ?.let { return fail(Problem.UNSUPPORTED_OPTION, "-C") }
        if (groups.size > MAX_GROUPS) return fail(Problem.TOO_MANY_GROUPS, groups.size.toString())
        return ParseResult.Ok(Strategy(groups), endpoint)
    }

    /** Acts on TLS connections to YouTube and on nothing else. */
    fun isYoutubeOnly(group: Group): Boolean {
        val hosts = group.hostValues().flatMap { it.removePrefix(":").split(' ', '\n') }.filter { it.isNotBlank() }
        return hosts.isNotEmpty() && hosts.all(ServiceDomains::isYoutube) && group.args.any { it.key == 'K' && it.value == "t" }
    }

    /** Mirrors the value checks of `parse_args` in the bundled engine. */
    fun isValid(arg: Arg): Boolean {
        val value = arg.value ?: return arg.key in FLAGS
        fun items(allowed: String) = value.split(',').all { it.length == 1 && it in allowed }
        fun numberIn(bounds: LongRange) = number.matches(value) && value.toLong() in bounds
        return when (arg.key) {
            's', 'd', 'o', 'q', 'f', 'O', 'r' -> offset.matches(value)
            't', 'g', 'm' -> numberIn(1L..255)
            'a' -> numberIn(0L..1000)
            'A' -> value.split(',').all { it in setOf("t", "r", "s", "n", "c") || it.matches(Regex("""p=\d{1,4}""")) }
            'L' -> items("osn")
            'K' -> items("thui")
            'M' -> items("rhd")
            'Q' -> value.split(',').all {
                it in setOf("r", "o", "rand", "orig") || it.matches(Regex("""m(size)?=-?\d{1,5}"""))
            }
            'n' -> value.isNotBlank() && value.length <= 253 && value.none { it.isWhitespace() }
            'e' -> value.length == 1 || value.matches(Regex("""\\(x[0-9a-fA-F]{1,2}|[0-7]{1,3}|[rntfbva\\])"""))
            'R' -> range.matches(value)
            'V' -> range.matches(value) && value.split('-').all { it.toLong() <= 65535 }
            'u', 'c', 'b' -> numberIn(1L..Int.MAX_VALUE.toLong() / 4) && (arg.key != 'c' || value.toLong() < 32767)
            'W', 'x' -> numberIn(0L..10_000)
            '/' -> numberIn(0L..32)
            'T' -> value.split(':').let { parts -> parts.size <= 4 && parts.all { it.toFloatOrNull()?.let { n -> n >= 0 } == true } }
            'J' -> value.split(',').all { it == "v2" || it == "drop" || it.matches(Regex("""pad=([1-9]\d?|100)""")) }
            'G' -> value.toFloatOrNull()?.let { it > 0 && it <= 60 } == true
            'C' -> ADDRESS.matchEntire(value)?.groupValues?.drop(1)?.all { it.toInt() <= 255 } == true
            'H', 'j', 'l' -> value.length > 1
            'I', '#' -> value.isNotBlank()
            else -> false
        }
    }
}
