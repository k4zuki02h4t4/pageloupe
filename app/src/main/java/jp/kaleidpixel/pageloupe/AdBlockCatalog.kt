package jp.kaleidpixel.pageloupe

import java.util.Locale

/**
 * The filter lists the app knows about (spec adblock-spec.md
 * section 3). The catalog in code is the single source of
 * truth for list URLs; docs/dependencies.md records the
 * adoption decisions. URLs were checked against primary
 * sources (uBlock Origin's assets.json, the lists' own
 * headers) on 2026-11-29. License labels: EasyList,
 * EasyPrivacy and the AdGuard entries were verified against
 * the licenses their distributors publish (2026-11-29);
 * for Peter Lowe's list only the distributor's published
 * reuse permission was verified. The remaining labels are
 * as researched when the catalog was built and are
 * recorded as unverified in docs/dependencies.md.
 * EasyList and EasyPrivacy are dual-licensed
 * (GPL-3.0-or-later / CC BY-SA 3.0); their labels show the
 * GPL side by the owner's decision of 2026-11-29, recorded
 * in docs/dependencies.md. Labels are display strings, not
 * SPDX identifiers.
 *
 * [id] doubles as the X-PageLoupe-Blocked attribution value,
 * so ids are short ASCII slugs and never change once shipped.
 */
object AdBlockCatalog {

    enum class Group { DEFAULT, REGION, EXTRA }

    class Entry(
        val id: String,
        val name: String,
        val url: String,
        val license: String,
        val group: Group,
        /** First languages this regional list serves (ISO 639
         * codes); empty for non-regional lists. */
        val languages: List<String> = emptyList(),
    ) {
        /** The consent unit: the host the device connects to
         * (spec section 5.1). */
        val distributor: String
            get() = PageFeaturePolicy.hostOf(url) ?: ""
    }

    const val ID_EASYLIST = "easylist"
    const val ID_EASYPRIVACY = "easyprivacy"
    const val ID_PETER_LOWE = "peter-lowe"
    const val ID_ADGUARD_JAPANESE = "adguard-japanese"

    /** The world-wide defaults, in merge order. The regional
     * default for the device's language is appended by
     * [defaultSet]. */
    val DEFAULTS: List<Entry> = listOf(
        Entry(
            ID_EASYLIST, "EasyList",
            "https://easylist.to/easylist/easylist.txt",
            "GPL-3.0 以降", Group.DEFAULT,
        ),
        Entry(
            ID_EASYPRIVACY, "EasyPrivacy",
            "https://easylist.to/easylist/easyprivacy.txt",
            "GPL-3.0 以降", Group.DEFAULT,
        ),
        Entry(
            ID_PETER_LOWE, "Peter Lowe's Ad and tracking server list",
            "https://pgl.yoyo.org/adservers/serverlist.php" +
                "?hostformat=adblockplus&showintro=0&mimetype=plaintext",
            "CC BY 3.0", Group.DEFAULT,
        ),
    )

    val REGIONS: List<Entry> = listOf(
        Entry(
            ID_ADGUARD_JAPANESE, "AdGuard Japanese filter",
            "https://filters.adtidy.org/extension/ublock/filters/7.txt",
            "GPL-3.0", Group.REGION, listOf("ja"),
        ),
        Entry(
            "easylist-germany", "EasyList Germany",
            "https://easylist.to/easylistgermany/easylistgermany.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("de"),
        ),
        Entry(
            "adguard-francais", "AdGuard Français",
            "https://filters.adtidy.org/extension/ublock/filters/16.txt",
            "GPL-3.0", Group.REGION, listOf("fr"),
        ),
        Entry(
            "ru-adlist", "RU AdList",
            "https://raw.githubusercontent.com/easylist/ruadlist/master/RuAdList-uBO.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("ru", "be", "kk", "uz"),
        ),
        Entry(
            "adguard-ukrainian", "AdGuard Ukrainian",
            "https://filters.adtidy.org/extension/ublock/filters/23.txt",
            "GPL-3.0", Group.REGION, listOf("uk"),
        ),
        Entry(
            "adguard-chinese", "AdGuard Chinese",
            "https://filters.adtidy.org/extension/ublock/filters/224.txt",
            "GPL-3.0", Group.REGION, listOf("zh"),
        ),
        Entry(
            "korean-list", "Korean filters (filteringdev)",
            "https://cdn.jsdelivr.net/npm/@filteringdev/filterslists-ko@latest/dist/filterslist-uBlockOrigin-classic.txt",
            "GPL-3.0", Group.REGION, listOf("ko"),
        ),
        Entry(
            "adguard-spanish", "AdGuard Spanish/Portuguese",
            "https://filters.adtidy.org/extension/ublock/filters/9.txt",
            "GPL-3.0", Group.REGION, listOf("es", "pt"),
        ),
        Entry(
            "adguard-dutch", "AdGuard Dutch",
            "https://filters.adtidy.org/extension/ublock/filters/8.txt",
            "GPL-3.0", Group.REGION, listOf("nl"),
        ),
        Entry(
            "adguard-turkish", "AdGuard Turkish",
            "https://filters.adtidy.org/extension/ublock/filters/13.txt",
            "GPL-3.0", Group.REGION, listOf("tr"),
        ),
        Entry(
            "easylist-italy", "EasyList Italy",
            "https://easylist-downloads.adblockplus.org/easylistitaly.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("it"),
        ),
        Entry(
            "polish-filters", "Polskie Filtry (Polish)",
            "https://raw.githubusercontent.com/MajkiIT/polish-ads-filter/master/polish-adblock-filters/adblock.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("pl"),
        ),
        Entry(
            "easylist-czech-slovak", "EasyList Czech and Slovak",
            "https://raw.githubusercontent.com/tomasko126/easylistczechandslovak/master/filters.txt",
            "GPL-3.0", Group.REGION, listOf("cs", "sk"),
        ),
        Entry(
            "indianlist", "IndianList",
            "https://easylist-downloads.adblockplus.org/indianlist.txt",
            "CC BY-SA 3.0", Group.REGION,
            listOf("hi", "bn", "ta", "te", "ml", "mr", "gu", "kn", "pa", "ne", "as"),
        ),
        Entry(
            "liste-ar", "Liste AR (Arabic)",
            "https://easylist-downloads.adblockplus.org/Liste_AR.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("ar"),
        ),
        Entry(
            "easylist-hebrew", "EasyList Hebrew",
            "https://raw.githubusercontent.com/easylist/EasyListHebrew/master/EasyListHebrew.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("he"),
        ),
        Entry(
            "persian-blocker", "PersianBlocker",
            "https://raw.githubusercontent.com/PersianBlocker/PersianBlocker/main/PersianBlocker.txt",
            "GPL-3.0", Group.REGION, listOf("fa"),
        ),
        Entry(
            "nordic-filters", "Dandelion Sprout's Nordic filters",
            "https://raw.githubusercontent.com/DandelionSprout/adfilt/master/NorwegianList.txt",
            "CC BY-SA 4.0", Group.REGION, listOf("nb", "nn", "no", "da"),
        ),
        Entry(
            "swedish-filter", "Frellwit's Swedish Filter",
            "https://raw.githubusercontent.com/lassekongo83/Frellwits-filter-lists/master/Frellwits-Swedish-Filter.txt",
            "GPL-3.0", Group.REGION, listOf("sv"),
        ),
        Entry(
            "finnish-list", "Adblock List for Finland",
            "https://raw.githubusercontent.com/finnish-easylist-addition/finnish-easylist-addition/gh-pages/Finland_adb.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("fi"),
        ),
        Entry(
            "abpvn", "ABPVN List (Vietnamese)",
            "https://raw.githubusercontent.com/abpvn/abpvn/master/filter/abpvn_ublock.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("vi"),
        ),
        Entry(
            "abpindo", "ABPindo (Indonesian/Malay)",
            "https://raw.githubusercontent.com/ABPindo/indonesianadblockrules/master/subscriptions/abpindo.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("id", "ms"),
        ),
        Entry(
            "easylist-thailand", "EasyList Thailand",
            "https://raw.githubusercontent.com/easylist-thailand/easylist-thailand/master/subscription/easylist-thailand.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("th"),
        ),
        Entry(
            "bulgarian-list", "Bulgarian Adblock list",
            "https://stanev.org/abp/adblock_bg.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("bg", "mk"),
        ),
        Entry(
            "easylist-lithuania", "EasyList Lithuania",
            "https://raw.githubusercontent.com/EasyList-Lithuania/easylist_lithuania/master/easylistlithuania.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("lt"),
        ),
        Entry(
            "latvian-list", "Latvian List",
            "https://raw.githubusercontent.com/Latvian-List/adblock-latvian/master/lists/latvian-list.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("lv"),
        ),
        Entry(
            "estonian-list", "Estonian filters",
            "https://ubo-et.lepik.io/list.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("et"),
        ),
        Entry(
            "greek-filters", "Greek AdBlock Filter",
            "https://www.void.gr/kargig/void-gr-filters.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("el"),
        ),
        Entry(
            "serbo-croatian", "Dandelion Sprout's Serbo-Croatian filters",
            "https://raw.githubusercontent.com/DandelionSprout/adfilt/master/SerboCroatianList.txt",
            "CC BY-SA 4.0", Group.REGION, listOf("hr", "sr", "bs"),
        ),
        Entry(
            "hufilter", "hufilter (Hungarian)",
            "https://cdn.jsdelivr.net/gh/hufilter/hufilter@gh-pages/hufilter-ublock.txt",
            "GPL-3.0", Group.REGION, listOf("hu"),
        ),
        Entry(
            "icelandic-list", "Icelandic ABP List",
            "https://raw.githubusercontent.com/brave/adblock-lists/master/custom/is.txt",
            "MPL-2.0", Group.REGION, listOf("is"),
        ),
        Entry(
            "romanian-road", "ROad Block List Light (Romanian)",
            "https://raw.githubusercontent.com/tcptomato/ROad-Block/master/road-block-filters-light.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("ro"),
        ),
        Entry(
            "slovenian-list", "Slovenian List",
            "https://raw.githubusercontent.com/betterwebleon/slovenian-list/master/filters.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("sl"),
        ),
        Entry(
            "albanian-list", "Adblock List for Albania",
            "https://raw.githubusercontent.com/AnXh3L0/blocklist/master/albanian-easylist-addition/Albania.txt",
            "CC BY-SA 3.0", Group.REGION, listOf("sq"),
        ),
    )

    val EXTRAS: List<Entry> = listOf(
        Entry(
            "adguard-mobile-ads", "AdGuard Mobile Ads filter",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            "GPL-3.0", Group.EXTRA,
        ),
        Entry(
            "fanboy-social", "Fanboy's Social Blocking List",
            "https://easylist.to/easylist/fanboy-social.txt",
            "CC BY-SA 3.0", Group.EXTRA,
        ),
        Entry(
            "hagezi-light", "HaGeZi Multi LIGHT",
            "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/light.txt",
            "GPL-3.0", Group.EXTRA,
        ),
        Entry(
            "hagezi-normal", "HaGeZi Multi NORMAL",
            "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/multi.txt",
            "GPL-3.0", Group.EXTRA,
        ),
    )

    val ALL: List<Entry> = DEFAULTS + REGIONS + EXTRAS

    fun byId(id: String): Entry? = ALL.firstOrNull { it.id == id }

    /**
     * The regional list for a first language (spec section
     * 3.1): the first catalog region whose language set
     * contains it. English and unknown languages get none --
     * the world-wide defaults already cover them.
     */
    fun regionalForLanguage(language: String): Entry? {
        val lang = language.lowercase(Locale.ROOT)
            .substringBefore('-').substringBefore('_')
        if (lang.isEmpty()) return null
        return REGIONS.firstOrNull { lang in it.languages }
    }

    /** The set enabled the first time the user turns blocking
     * on: the world-wide defaults plus the device's regional
     * list, when one exists. */
    fun defaultSet(firstLanguage: String): List<Entry> {
        val regional = regionalForLanguage(firstLanguage)
        return if (regional == null) {
            DEFAULTS
        } else {
            DEFAULTS + regional
        }
    }
}
