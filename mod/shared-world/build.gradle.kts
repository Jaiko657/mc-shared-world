import java.util.UUID
import net.fabricmc.loom.api.LoomGradleExtensionAPI

// Mojang publishes Minecraft 26.1 and later with readable names, so there is
// nothing to remap. Loom has a separate plugin for that. A plugins block can't
// choose between the two, so the plugin is applied and configured by name.
val remapped = stonecutter.eval(stonecutter.current.version, "<26.1")
apply(plugin = if (remapped) "dev.architectury.loom" else "dev.architectury.loom-no-remap")
val loom = extensions.getByType<LoomGradleExtensionAPI>()

fun prop(name: String) = property(name) as String

val minecraft = stonecutter.current.version
val loader = prop("loom.platform")
val javaVersion = prop("java_version").toInt()
val modId = prop("mod_id")

// <id>-<version>-<loader>-<minecraft>.jar, the usual naming for mod jars, so a
// download can go straight into the mods/ folder.
version = "${prop("mod_version")}-$loader-$minecraft"
group = prop("mod_group_id")
the<BasePluginExtension>().archivesName = modId

the<JavaPluginExtension>().toolchain.languageVersion = JavaLanguageVersion.of(javaVersion)

repositories {
    mavenCentral()
    maven("https://maven.neoforged.net/releases/")
    // Loom adds Forge's site. See settings.gradle.kts for why it is limited.
    withType<MavenArtifactRepository>().configureEach {
        if (url.host == "maven.minecraftforge.net") content {
            includeGroupByRegex("net\\.minecraftforge.*|cpw\\.mods.*|de\\.oceanlabs.*")
        }
    }
}

dependencies {
    "minecraft"("com.mojang:minecraft:$minecraft")
    if (remapped) "mappings"(loom.officialMojangMappings())
    val mod = if (remapped) "modImplementation" else "implementation"
    when (loader) {
        "fabric" -> {
            mod("net.fabricmc:fabric-loader:${prop("fabric_loader")}")
            mod("net.fabricmc.fabric-api:fabric-api:${prop("fabric_api")}")
        }
        "forge" -> "forge"("net.minecraftforge:forge:${prop("loader_version")}")
        "neoforge" -> "neoForge"("net.neoforged:neoforge:${prop("loader_version")}")
    }
    "implementation"(project(":shared-world-core"))
}

// The UUID Minecraft gives an offline player, without dashes as --uuid wants it.
fun offlineUuid(name: String) =
    UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray()).toString().replace("-", "")

loom.apply {
    if (loader == "forge") forge.mixinConfig("$modId.mixins.json")

    // Two clients with separate game folders, so two players can be tested
    // side by side against one sync server without real accounts.
    fun client(run: String, player: String) = runs.maybeCreate(run).apply {
        client()
        runDir = "run/$run"
        vmArg("-Xmx2G")
        programArgs("--username", player, "--uuid", offlineUuid(player))
    }
    client("client", "ClientA")
    client("client2", "ClientB")

    // Development runs load the sync library as part of the mod.
    mods.maybeCreate("main").apply {
        sourceSet(the<SourceSetContainer>()["main"])
        sourceSet("main", project(":shared-world-core"))
    }
}

tasks.named<Jar>("jar") {
    // Bundle the sync library, so players install a single file.
    dependsOn(":shared-world-core:classes")
    from(project(":shared-world-core").layout.buildDirectory.dir("classes/java/main"))
}

tasks.named<ProcessResources>("processResources") {
    val values = mapOf(
        "id" to modId,
        "name" to prop("mod_name"),
        "license" to prop("mod_license"),
        "version" to prop("mod_version"),
        "java" to prop("java_version"),
        "minecraft_range" to prop("minecraft_range"),
        "loader_range" to (findProperty("loader_range") ?: ""),
        "fabric_loader" to prop("fabric_loader"),
    )
    inputs.properties(values)

    val metadata = mapOf(
        "fabric" to "fabric.mod.json",
        "forge" to "META-INF/mods.toml",
        "neoforge" to "META-INF/neoforge.mods.toml",
    )
    exclude(metadata.filterKeys { it != loader }.values)
    // Only Forge asks for this file. The other loaders make their own.
    if (loader != "forge") exclude("pack.mcmeta")
    filesMatching(listOf(metadata.getValue(loader), "$modId.mixins.json")) { expand(values) }
}

// Every target's finished jar in one place, for the release and deploy scripts.
val collectJar = tasks.register<Copy>("collectJar") {
    from(tasks.named(if (remapped) "remapJar" else "jar"))
    into(rootProject.layout.buildDirectory.dir("jars"))
}
tasks.named("build") { dependsOn(collectJar) }
