package io.github.romanvht.byedpi.autotune.core

import kotlin.random.Random

/** One set of checks, the same for every candidate that is compared. */
data class ProbePlan(
    val probes: List<ProbeSpec>,
    val control: ProbeSpec?,
    /** All known video servers. When present, the video part of [probes] is chosen from them. */
    val pool: List<ProbeSpec> = emptyList(),
    /** Checks beyond reachability. Null when the target is not YouTube. */
    val extras: Extras? = null,
) {
    /** The pages in [indexes] name the current version of the large file. */
    data class Extras(
        val indexes: List<String> = listOf("https://www.youtube.com/iframe_api", "https://www.youtube-nocookie.com/iframe_api"),
        val quicPort: Int = 443,
    )

    /**
     * Servers the control could not open come first: only there can another strategy be better.
     * A few open ones stay in the set to notice losses.
     */
    fun withServers(failed: List<ProbeSpec>, opened: List<ProbeSpec>): ProbePlan {
        val size = probes.count { it.part == Part.YOUTUBE_VIDEO }
        val guards = minOf(GUARDS, opened.size)
        val hard = failed.take(size - guards)
        val chosen = hard + opened.take(size - hard.size)
        if (chosen.isEmpty()) return this
        val (media, others) = probes.filter { it.part != Part.YOUTUBE_VIDEO }.partition { it.part == Part.YOUTUBE_MEDIA }
        return copy(probes = media + chosen + others)
    }

    val hasMedia: Boolean get() = probes.any { it.part == Part.YOUTUBE_MEDIA }

    companion object {
        private const val SMALL = 16 * 1024
        private const val GUARDS = 2
        private const val IMAGE = 192 * 1024
        const val MEDIA_QUICK = 192 * 1024
        const val MEDIA_EXTENDED = 384 * 1024
        /** Flows were seen cut at 0.93 to 1.06 MB. */
        const val LARGE = 1280 * 1024
        /** Flows to some networks were seen cut after 14 to 34 KB. */
        const val FLOW = 40 * 1024
        private val PLAYER = Regex("""/s/player/([0-9a-f]{6,16})/""")

        /** The player script of YouTube is about 3 MB. [index] is the text of the page that names it. */
        fun largeFile(indexUrl: String, index: String): ProbeSpec? {
            val version = PLAYER.find(index.replace("\\/", "/"))?.groupValues?.get(1) ?: return null
            return ProbeSpec(Part.YOUTUBE_LARGE, "${indexUrl.substringBeforeLast('/')}/s/player/$version/player_ias.vflset/en_US/base.js", Expect.FILE, LARGE)
        }

        fun flow(server: ProbeSpec) = ProbeSpec(Part.YOUTUBE_FLOW, server.url.substringBeforeLast('/') + "/", Expect.FLOW, FLOW)

        const val MAX_CUSTOM_QUICK = 6
        const val MAX_CUSTOM_EXTENDED = 10

        private fun reach(part: Part, url: String) = ProbeSpec(part, url, Expect.AVAILABILITY, SMALL)

        fun create(
            target: Target,
            mode: SearchMode,
            seed: Long,
            videoHosts: List<String>,
            customSites: List<String> = emptyList(),
            /** Optional direct link to a video or audio file given by the person. */
            mediaUrl: String? = null,
        ): ProbePlan {
            val random = Random(seed)
            val quick = mode == SearchMode.QUICK
            val both = target == Target.BOTH
            val probes = mutableListOf<ProbeSpec>()
            val pool = mutableListOf<ProbeSpec>()
            if (target == Target.YOUTUBE || both) {
                videoHosts.filter { ProbeClient.parseHttps("https://$it/") != null }.distinct().shuffled(random)
                    .mapTo(pool) { reach(Part.YOUTUBE_VIDEO, "https://$it/generate_204") }
                probes += pool.take(if (quick) 5 else 8)
                probes += reach(Part.YOUTUBE_API, "https://youtubei.googleapis.com/generate_204")
                if (!quick || !both) {
                    probes += ProbeSpec(Part.YOUTUBE_THUMBS, "https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg", Expect.IMAGE, IMAGE)
                }
                probes += reach(Part.YOUTUBE_UI, "https://www.youtube.com/generate_204")
                if (mediaUrl != null) {
                    probes.add(0, ProbeSpec(Part.YOUTUBE_MEDIA, mediaUrl, Expect.MEDIA, if (quick) MEDIA_QUICK else MEDIA_EXTENDED))
                }
            }
            if (target == Target.INSTAGRAM || both) {
                probes += reach(Part.INSTAGRAM_API, "https://i.instagram.com/")
                probes += reach(Part.INSTAGRAM_MEDIA, "https://static.cdninstagram.com/")
                if (!both) {
                    probes += reach(Part.INSTAGRAM_API, "https://graph.instagram.com/")
                    probes += reach(Part.INSTAGRAM_MEDIA, "https://scontent.cdninstagram.com/")
                }
            }
            if (target == Target.CUSTOM) {
                customSites.mapNotNull(::customUrl).distinct().shuffled(random)
                    .take(if (quick) MAX_CUSTOM_QUICK else MAX_CUSTOM_EXTENDED)
                    .mapTo(probes) { reach(Part.CUSTOM, it) }
            }
            return ProbePlan(probes, reach(Part.CONTROL, "https://www.gstatic.com/generate_204"), pool,
                Extras().takeIf { target == Target.YOUTUBE || both })
        }

        fun customUrl(site: String): String? {
            val text = site.trim()
            val url = if ("://" in text) text else "https://$text"
            return url.takeIf { ProbeClient.parseHttps(it) != null }
        }
    }
}
