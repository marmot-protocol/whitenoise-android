// Set a security floor without retaining modules AGP no longer requests.
buildscript {
    val bouncyCastleVersion = providers.gradleProperty("bouncycastle.version").get()

    dependencies {
        constraints {
            classpath("org.bouncycastle:bcprov-jdk18on:$bouncyCastleVersion") {
                because("Bouncy Castle 1.86 includes the 1.85 and 1.86 security fixes")
            }
            classpath("org.bouncycastle:bcpkix-jdk18on:$bouncyCastleVersion") {
                because("keep Bouncy Castle build modules on one security-fixed release")
            }
            classpath("org.bouncycastle:bcutil-jdk18on:$bouncyCastleVersion") {
                because("keep Bouncy Castle build modules on one security-fixed release")
            }
        }
    }
}

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.baselineprofile) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.kover) apply false
}

subprojects {
    tasks.withType<Test>().configureEach {
        // android-ci sets the worker count per runner; local and other workflow runs stay serial.
        maxParallelForks = providers.gradleProperty("ciTestForks").map(String::toInt).getOrElse(1)

        // android-ci splits the app unit suite across parallel jobs. Top-level test classes listed in
        // config/unit-test-shard-weights.tsv (measured seconds) are packed longest-first onto the
        // least-loaded shard; unlisted classes fall back to their name's String.hashCode. Nested
        // classes stay with their outer class, and every runner computes the same assignment.
        val shard = providers.gradleProperty("ciTestShard").map(String::toInt)
        val shardCount = providers.gradleProperty("ciTestShardCount").map(String::toInt)
        if (shard.isPresent && name.matches(Regex("test.*UnitTest"))) {
            val index = shard.get()
            val count = shardCount.get()
            require(count > 0 && index in 0 until count) { "ciTestShard $index is outside 0 until $count" }
            val weights = rootProject.file("config/unit-test-shard-weights.tsv")
            inputs.file(weights).withPropertyName("unitTestShardWeights").optional()
            val assigned = packShards(weights, count)
            exclude { element ->
                val path = element.relativePath.pathString
                if (element.isDirectory || !path.endsWith(".class")) return@exclude false
                val owner = path.removeSuffix(".class").substringBefore('$')
                (assigned[owner] ?: Math.floorMod(owner.hashCode(), count)) != index
            }
        }

        // Reuse compilation/analysis outputs, but execute assertions in each
        // fresh CI job, including screenshot comparisons against the baselines.
        val isCi = providers.environmentVariable("CI").map { it == "true" }.getOrElse(false)
        outputs.doNotCacheIf("CI test assertions must execute") { isCi }
    }
}

/** Longest-processing-time packing of `class<TAB>seconds` rows into [count] shards. */
fun packShards(weights: File, count: Int): Map<String, Int> {
    if (!weights.isFile) return emptyMap()
    val rows = weights.readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line -> line.split('\t').let { it[0] to it[1].toDouble() } }
        .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
    val load = DoubleArray(count)
    return rows.associate { (owner, seconds) ->
        val target = load.indices.minWith(compareBy<Int> { load[it] }.thenBy { it })
        load[target] += seconds
        owner to target
    }
}
