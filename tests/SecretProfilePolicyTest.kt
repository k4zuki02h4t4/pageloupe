package tests

import jp.kaleidpixel.pageloupe.SecretProfilePolicy

/**
 * JVM unit tests for the secret-tab profile decisions
 * (SecretProfilePolicy.kt): which profile a new tab's WebView is
 * assigned, and when the secret profile is wiped. The androidx.webkit
 * calls behind the decisions (SecretProfile.kt) need a real WebView
 * implementation and are exercised on device.
 */

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (cond) {
        println("ok   $name")
    } else {
        failures++
        println("FAIL $name $detail")
    }
}

fun main() {
    // Profile assignment: only secret tabs move, and only where
    // multi-profile is supported. Everything else stays on the
    // default profile (null). The assigned name is the current
    // generation's, supplied by the caller.
    val generation = SecretProfilePolicy.generationName("0123abcdef")
    check(
        "secret + supported gets the current generation",
        SecretProfilePolicy.profileNameFor(
            secret = true, multiProfileSupported = true, currentGenerationName = generation
        ) == generation
    )
    check(
        "secret + supported without a generation stays on the default profile",
        SecretProfilePolicy.profileNameFor(
            secret = true, multiProfileSupported = true, currentGenerationName = null
        ) == null
    )
    check(
        "secret + unsupported stays on the default profile",
        SecretProfilePolicy.profileNameFor(
            secret = true, multiProfileSupported = false, currentGenerationName = generation
        ) == null
    )
    check(
        "normal + supported stays on the default profile",
        SecretProfilePolicy.profileNameFor(
            secret = false, multiProfileSupported = true, currentGenerationName = generation
        ) == null
    )
    check(
        "normal + unsupported stays on the default profile",
        SecretProfilePolicy.profileNameFor(
            secret = false, multiProfileSupported = false, currentGenerationName = generation
        ) == null
    )
    check(
        "secret profile name is not the default profile name",
        SecretProfilePolicy.SECRET_PROFILE_NAME != "Default" &&
            SecretProfilePolicy.SECRET_PROFILE_NAME.isNotBlank(),
        SecretProfilePolicy.SECRET_PROFILE_NAME
    )

    // Generation names: built from the prefix, and recognised as
    // members of the secret family for the app-start sweep.
    check(
        "generation name is prefix + suffix",
        generation == "pageloupe-secret-0123abcdef",
        generation
    )
    check(
        "a generation name is a secret profile name",
        SecretProfilePolicy.isSecretProfileName(generation)
    )
    check(
        "the legacy fixed name is a secret profile name",
        SecretProfilePolicy.isSecretProfileName(SecretProfilePolicy.SECRET_PROFILE_NAME)
    )
    check(
        "a generation name differs from the legacy fixed name",
        generation != SecretProfilePolicy.SECRET_PROFILE_NAME
    )
    check(
        "a lookalike name without the separator is not a secret profile name",
        !SecretProfilePolicy.isSecretProfileName("pageloupe-secretive")
    )

    // Sweep targets: the secret family on disk, minus the current
    // generation, and never another partition's name.
    val onDisk = listOf(
        SecretProfilePolicy.SECRET_PROFILE_NAME,
        generation,
        SecretProfilePolicy.generationName("fedcba3210"),
        "pageloupe-devtools",
        "Default"
    )
    check(
        "sweep targets exclude the current generation and other partitions",
        SecretProfilePolicy.sweepTargets(onDisk, generation) == listOf(
            SecretProfilePolicy.SECRET_PROFILE_NAME,
            SecretProfilePolicy.generationName("fedcba3210")
        ),
        SecretProfilePolicy.sweepTargets(onDisk, generation).toString()
    )
    check(
        "sweep targets with no current generation take the whole family",
        SecretProfilePolicy.sweepTargets(onDisk, null) == listOf(
            SecretProfilePolicy.SECRET_PROFILE_NAME,
            generation,
            SecretProfilePolicy.generationName("fedcba3210")
        ),
        SecretProfilePolicy.sweepTargets(onDisk, null).toString()
    )
    check(
        "sweep targets of an empty disk are empty",
        SecretProfilePolicy.sweepTargets(emptyList(), null).isEmpty()
    )

    // Wipe decision after a close: the profile exists only for
    // live secret tabs, and only a secret close can trigger it.
    check(
        "secret close, none remain: wipe",
        SecretProfilePolicy.shouldWipeAfterSecretClose(closedWasSecret = true, remainingSecretTabs = 0)
    )
    check(
        "secret close, one remains: keep",
        !SecretProfilePolicy.shouldWipeAfterSecretClose(closedWasSecret = true, remainingSecretTabs = 1)
    )
    check(
        "secret close, several remain: keep",
        !SecretProfilePolicy.shouldWipeAfterSecretClose(closedWasSecret = true, remainingSecretTabs = 5)
    )
    check(
        "normal close, none remain: keep",
        !SecretProfilePolicy.shouldWipeAfterSecretClose(closedWasSecret = false, remainingSecretTabs = 0)
    )
    check(
        "normal close, some remain: keep",
        !SecretProfilePolicy.shouldWipeAfterSecretClose(closedWasSecret = false, remainingSecretTabs = 3)
    )

    println("SecretProfilePolicyTest: $checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
