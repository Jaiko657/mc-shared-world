#!/usr/bin/env bash
# Prepares a Claude cloud container, or another Debian or Ubuntu machine, to
# build the mod. Safe to run again. Needs root.
set -euo pipefail

# Each Minecraft version compiles with the Java it needs.
missing=()
for java in 17 21 25; do
  compgen -G "/usr/lib/jvm/java-$java-openjdk-*/bin/javac" > /dev/null || missing+=("openjdk-$java-jdk-headless")
done
if [ "${#missing[@]}" -gt 0 ]; then
  apt-get update -q
  DEBIAN_FRONTEND=noninteractive apt-get install -y -q "${missing[@]}"
fi

# Maven Central often refuses cloud addresses for asking too much (error 429).
# Google's copy of it doesn't.
mkdir -p ~/.gradle/init.d
cat > ~/.gradle/init.d/maven-central-mirror.gradle <<'GRADLE'
def useMirror = { repositories ->
    repositories.withType(MavenArtifactRepository).configureEach {
        if (it.url.toString().startsWith('https://repo.maven.apache.org/maven2')) {
            it.url = uri('https://maven-central.storage-download.googleapis.com/maven2/')
        }
    }
}
beforeSettings { settings ->
    useMirror(settings.pluginManagement.repositories)
    useMirror(settings.dependencyResolutionManagement.repositories)
}
allprojects { project ->
    useMirror(project.buildscript.repositories)
    useMirror(project.repositories)
}
GRADLE
echo "Ready. Now run: python3 scripts/signoff.py"
