# Rebuild the bundled debug runtime

Check out the Datapack Sandbox commit in [VERSION.txt](VERSION.txt) and run `./gradlew :cli:fatJar` with JDK 25. Use `.\gradlew.bat :cli:fatJar` on Windows. [DatapackSandbox source](https://github.com/Alumopper/DatapackSandbox)

From this plugin project run `updateDatapackSandboxService -PdatapackSandboxCliJar=<path-to-datapack-sandbox-cli.jar>` with the JAR from `cli/build/libs`. Record the source commit and SHA-256 of the shipped JAR in `VERSION.txt`. Check the 26.3 profile, JSONL protocol 1, and rendering with the bundled artifact before packaging the plugin.
