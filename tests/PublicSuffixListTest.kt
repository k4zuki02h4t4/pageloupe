package tests

import jp.kaleidpixel.pageloupe.PublicSuffixList
import java.io.File

// JVM tests for the bundled Public Suffix List
// (adblock-spec.md section 2.4): the prevailing-rule
// algorithm over the REAL bundled data (the suite reads the
// shipped asset), covering exact rules, wildcard rules
// (*.kawasaki.jp), exception rules (!city.kawasaki.jp), the
// implicit "*" fallback, and IP / single-label hosts.
// Run via the runUnitTests Gradle task.

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

fun main() {
    val bytes = File("app/src/main/assets/psl.bin").readBytes()
    val psl = PublicSuffixList.parse(bytes)

    // Exact rules.
    check("co.jp is a public suffix", psl.isPublicSuffix("co.jp"))
    check("com is a public suffix", psl.isPublicSuffix("com"))
    check("github.io is a public suffix", psl.isPublicSuffix("github.io"))
    check(
        "example.co.jp is not a public suffix",
        !psl.isPublicSuffix("example.co.jp"),
    )
    check(
        "example.github.io is not a public suffix",
        !psl.isPublicSuffix("example.github.io"),
    )
    check(
        "registrable of www.example.co.jp",
        psl.registrableDomain("www.example.co.jp") == "example.co.jp",
    )
    check(
        "registrable of a.b.example.com",
        psl.registrableDomain("a.b.example.com") == "example.com",
    )
    check(
        "registrable of a public suffix is itself",
        psl.registrableDomain("co.jp") == "co.jp",
    )

    // Wildcard rule: *.kawasaki.jp makes any single label
    // under kawasaki.jp a public suffix.
    check(
        "wildcard: foo.kawasaki.jp is a public suffix",
        psl.isPublicSuffix("foo.kawasaki.jp"),
    )
    check(
        // foo.kawasaki.jp IS the suffix (the wildcard rule),
        // so the registrable domain adds the one label above
        // it: the whole host.
        "wildcard: registrable of www.foo.kawasaki.jp",
        psl.registrableDomain("www.foo.kawasaki.jp") ==
            "www.foo.kawasaki.jp",
    )

    // Exception rule: !city.kawasaki.jp pulls city back out.
    check(
        "exception: city.kawasaki.jp is not a public suffix",
        !psl.isPublicSuffix("city.kawasaki.jp"),
    )
    check(
        "exception: registrable of www.city.kawasaki.jp",
        psl.registrableDomain("www.city.kawasaki.jp") == "city.kawasaki.jp",
    )

    // Implicit "*" rule for unlisted TLDs.
    check(
        "unlisted tld: registrable of a.example.zzz",
        psl.registrableDomain("a.example.zzz") == "example.zzz",
    )

    // IP literals and single labels are their own site unit.
    check(
        "ipv4 is its own registrable domain",
        psl.registrableDomain("192.168.0.1") == "192.168.0.1",
    )
    check(
        "single label is its own registrable domain",
        psl.registrableDomain("localhost") == "localhost",
    )
    check(
        "single label counts as a public suffix",
        psl.isPublicSuffix("localhost"),
    )

    // Same-site comparisons the $third-party decision uses.
    check(
        "same site: subdomains of one registrable domain",
        psl.sameSite("a.example.com", "b.example.com"),
    )
    check(
        "different site: two names under co.jp",
        !psl.sameSite("example.co.jp", "other.co.jp"),
    )
    check(
        "same site: identical hosts",
        psl.sameSite("example.com", "example.com"),
    )

    if (failures > 0) {
        println("PublicSuffixListTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("PublicSuffixListTest: all $checks checks passed")
}
