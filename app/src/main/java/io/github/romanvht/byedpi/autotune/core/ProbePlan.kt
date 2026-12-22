package io.github.romanvht.byedpi.autotune.core

import kotlin.random.Random

/** One fixed set of checks. Every candidate of a session gets exactly the same set. */
data class ProbePlan(val probes: List<ProbeSpec>, val control: ProbeSpec?) {
    val hasMedia: Boolean get() = probes.any { it.part == Part.YOUTUBE_MEDIA }

    companion object {
        private const val SMALL = 16 * 1024
        private const val IMAGE = 192 * 1024
        const val MEDIA_QUICK = 192 * 1024
        const val MEDIA_EXTENDED = 384 * 1024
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
            if (target == Target.YOUTUBE || both) {
                val servers = videoHosts.filter { ProbeClient.parseHttps("https://$it/") != null }.distinct()
                    .shuffled(random).take(if (quick) 3 else 5)
                servers.mapTo(probes) { reach(Part.YOUTUBE_VIDEO, "https://$it/generate_204") }
                probes += reach(Part.YOUTUBE_API, "https://youtubei.googleapis.com/generate_204")
                if (!quick || !both) {
                    probes += ProbeSpec(Part.YOUTUBE_THUMBS, "https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg", Expect.IMAGE, IMAGE)
                }
                if (!quick) probes += reach(Part.YOUTUBE_UI, "https://www.youtube.com/generate_204")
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
            return ProbePlan(probes, reach(Part.CONTROL, "https://www.gstatic.com/generate_204"))
        }

        fun customUrl(site: String): String? {
            val text = site.trim()
            val url = if ("://" in text) text else "https://$text"
            return url.takeIf { ProbeClient.parseHttps(it) != null }
        }
    }
}
