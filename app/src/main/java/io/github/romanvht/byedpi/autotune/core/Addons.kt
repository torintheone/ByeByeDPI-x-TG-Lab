package io.github.romanvht.byedpi.autotune.core

/** Ways to reach YouTube that do not depend on how the ClientHello is cut. */
object Addons {
    /** Variants for UDP port 443. The engine cannot see names there, so they act on all QUIC traffic. */
    val quicVariants: List<List<Arg>> = listOf(
        listOf(Arg('J', "v2")),
        listOf(Arg('J', "pad=32")),
        listOf(Arg('J', "v2,pad=32")),
        listOf(Arg('a', "6")),
        listOf(Arg('J', "v2,pad=32"), Arg('a', "3")),
    )

    private const val REPLY_TIMEOUT = "1.5"
    private const val VIDEO_HOSTS = ":googlevideo.com"

    fun quic(strategy: Strategy, variant: List<Arg>): Strategy {
        val old = strategy.groups.first()
        val replaces = strategy.groups.size > 1 && isQuic(old) && strategy.groups[1].trigger == "n"
        // The listening address and other global options are kept in the first group.
        val global = old.args.filter { it.key in "ip" || it.key in CommandSyntax.GLOBAL }
        val rest = if (replaces) strategy.groups.drop(1)
            else listOf(Group("n", old.args - global.toSet())) + strategy.groups.drop(1)
        return Strategy(listOf(Group(null, global + Arg('K', "u") + Arg('V', "443") + variant)) + rest)
    }

    private fun isQuic(group: Group) = Arg('K', "u") in group.args && Arg('V', "443") in group.args

    /**
     * When a video server does not answer, the same connection is opened to [address], which is
     * another Google server. The name in the ClientHello stays, so the app notices nothing.
     */
    fun address(strategy: Strategy, address: String): Strategy {
        val groups = strategy.groups.filterNot { group -> group.args.any { it.key == 'C' } }
        val own = CommandComposer.splitOwn(Strategy(groups)).first.size
        // The way of cutting that is already known to pass, without filters.
        val source = groups.firstOrNull { group -> group.args.any { it.key in "sdoqfr" } }?.args.orEmpty()
        val cutting = source.filter { it.key in "sdoqfrtnQSmeO" }
        val group = Group("t", listOf(
            Arg('G', REPLY_TIMEOUT), Arg('K', "t"), Arg('H', VIDEO_HOSTS), Arg('C', "tcp://$address:443"),
        ) + cutting)
        val position = if (own > 0) own else groups.size
        return Strategy(groups.take(position) + group + groups.drop(position))
    }
}
