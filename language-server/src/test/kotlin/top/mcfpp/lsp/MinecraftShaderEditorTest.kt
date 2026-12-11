package top.mcfpp.lsp

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import top.mcfpp.language.shader.ShaderEditor
import top.mcfpp.language.shader.ShaderWorkspace
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

class MinecraftShaderEditorTest {
    @TempDir lateinit var root: Path

    private val engine = ShaderEditor()

    private fun put(relative: String, text: String): Path = root.resolve(relative).also {
        it.parent.createDirectories()
        it.writeText(text)
        engine.invalidate()
    }

    private fun open(file: Path, text: String, overlays: Map<Path, String> = emptyMap(), client: Path? = null) =
        assertNotNull(engine.open(file, text, overlays, listOf(root), client))

    @Test fun standaloneShaderSyntaxCompletionAndOfflineDocs() {
        put("pack.mcmeta", """{"pack":{"pack_format":64}}""")
        val source = """
            #version 150
            #moj_import <minecraft:fog.glsl>
            struct Surface { vec4 tint; };
            void main() {
                Surface surface;
                vec4 modified = surface.tint;
                float alpha = clamp(1.0, 0.0, 1.0);
                gl_Position = modified;
            }
        """.trimIndent()
        val file = put("assets/test/shaders/core/demo.vsh", source)
        assertTrue(open(file, source).diagnostics().isEmpty())
        val missingSemi = source.replace("Surface surface;", "Surface surface")
        assertTrue(open(file, missingSemi).diagnostics().any { it.message() == "Expected ';'" })
        val incomplete = source.replace("surface.tint", "surface.t")
        val offset = incomplete.indexOf("surface.t") + "surface.t".length
        assertEquals(listOf("tint"), open(file, incomplete).completion(offset, "en").map { it.label() })
        val doc = open(file, source)
        assertContains(doc.information(source.indexOf("clamp"), "zh-cn")!!.markdown(), "分量")
        assertContains(doc.information(source.indexOf("clamp"), "en")!!.markdown(), "https://registry.khronos.org/")
        val vanilla = assertNotNull(doc.information(source.indexOf("fog.glsl"), "en"))
        assertContains(vanilla.markdown(), "Minecraft 1.21.8")
        assertNull(vanilla.destination())
        assertNull(engine.open(root.resolve("other/demo.vsh"), source, emptyMap(), listOf(root), null))
    }

    @Test fun minecraftConditionalBranchesProvideSymbolsAndSyntaxDiagnostics() {
        put("pack.mcmeta", """{"pack":{"min_format":[97,1],"max_format":[97,1]}}""")
        put("assets/test/shaders/include/helpers.glsl", "float variantHelper(float x) { return x; }")
        val source = """
            #version 330
            #ifdef OIT_ACCUMULATE
            #include <test:helpers.glsl>
            #endif
            layout(location=0) out vec4 fragColor;
            void main() {
                #ifdef OIT_ACCUMULATE
                float variantAmount = 1.0;
                fragColor = vec4(variantHelper(variantAmount));
                #elif defined(IS_GUI)
                fragColor = vec4(0.5);
                #else
                fragColor = vec4(0.0);
                #endif
                #if 0
                undefined syntax = {
                #endif
            }
        """.trimIndent()
        val file = put("assets/test/shaders/core/conditional.fsh", source)
        val document = open(file, source)
        assertEquals(emptyList(), document.diagnostics())
        val call = source.indexOf("variantHelper(")
        val argument = source.indexOf("variantAmount)", call)
        assertContains(document.completion(call + 10, "en").map { it.label() }, "variantHelper")
        assertContains(document.completion(argument + 10, "en").map { it.label() }, "variantAmount")
        val broken = source.replace("variantHelper(variantAmount));", "variantHelper(variantAmount))")
            .replace("fragColor = vec4(0.5);", "fragColor = vec4(0.5)")
        val problems = open(file, broken).diagnostics()
        val expected = listOf("variantHelper(variantAmount))", "fragColor = vec4(0.5)")
        for (line in expected) {
            assertTrue(problems.any { it.start() == broken.indexOf(line) + line.length - 1 && it.message() == "Expected ';'" })
        }
    }

    @Test fun undefinedVariablesRespectGLSLScopeImportsAndMacros() {
        put("pack.mcmeta", """{"pack":{"min_format":[97,1],"max_format":[97,1]}}""")
        val imported = put("assets/test/shaders/include/common.glsl", """
            layout(std140) uniform Imported { vec4 tint; };
            #define FACTOR (0.5)
        """.trimIndent())
        val source = """
            #version 330
            #include <test:common.glsl>
            layout(location=0) out vec4 fragColor;
            void main() {
                vec4 tint = tint * FACTOR;
                for (int i = 0; i < 2; i++) {
                    float local = tint[i];
                }
                #ifdef OIT_ACCUMULATE
                tint.a = unknownInBranch;
                #endif
                fragColor = tint + vec4(gl_FragCoord.y, local, later, typo);
                float later = 1.0;
            }
        """.trimIndent()
        val file = put("assets/test/shaders/core/missing.fsh", source)
        val undefined = open(file, source).diagnostics()
        assertEquals(setOf("unknownInBranch", "local", "later", "typo"),
            undefined.map { source.substring(it.start(), it.end()) }.toSet())
        assertTrue(undefined.all { it.unresolvedName() })
        val overlay = mapOf(imported to "layout(std140) uniform Imported { vec4 tint, typo; };\n#define FACTOR (0.5)")
        assertTrue(open(file, source, overlay).diagnostics().none { it.message() == "Undefined GLSL variable 'typo'" })
    }

    @Test fun customAssetsAndUnsavedIncludeOverrideVanilla() {
        put("mcfpp.toml", """schema=1
            |version="26.3"
            |assetsPath="custom"
        """.trimMargin())
        val override = put("custom/minecraft/shaders/include/fog.glsl", "float localFog() { return 0.0; }")
        val before = """
            #version 330
            #include "minecraft:fog.glsl"
            void main() { gl_Position = vec4(localF); }
        """.trimIndent()
        val file = put("custom/example/shaders/core/demo.vsh", before)
        val offset = before.indexOf("(localF") + "(localF".length
        assertEquals(listOf("localFog"), open(file, before).completion(offset, "en").map { it.label() })
        val after = open(file, before, mapOf(override to "float localFogNew() { return 1.0; }"))
        assertEquals(listOf("localFogNew"), after.completion(offset, "en").map { it.label() })
        assertEquals(override.toString(), after.information(before.indexOf("fog.glsl"), "en")!!.destination().path())
        assertTrue(open(file, before.replace("#include", "#moj_import")).diagnostics().any { it.message().contains("uses #include") })
        assertTrue(open(file, before.replace("fog.glsl", "missing.glsl")).diagnostics().any { it.message().contains("Missing shader import") })
    }

    @Test fun dependencyZipAndOverlayShareResolution() {
        put("mcfpp.toml", """schema=1
            |version="26.3"
            |[[packs]]
            |id="dependency"
            |kind="resourcepack"
            |path="shaders.zip"
            |bundle=false
        """.trimMargin())
        val zipPath = root.resolve("shaders.zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            val files = mapOf(
                "pack.mcmeta" to """{"pack":{"min_format":[97,1],"max_format":[97,1]},
                    "overlays":{"entries":[{"directory":"new","min_format":[97,1],"max_format":[97,1]}]}}""",
                "assets/dep/shaders/include/util.glsl" to "float oldHelper() { return .0; }",
                "new/assets/dep/shaders/include/util.glsl" to "float newHelper() { return .0; }",
            )
            files.forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        val source = "#version 330\n#include <dep:util.glsl>\nvoid main() { gl_Position = vec4(newH); }"
        val file = put("src/main/resources/assets/test/shaders/core/demo.vsh", source)
        val editor = open(file, source)
        assertEquals(listOf("newHelper"), editor.completion(source.indexOf("newH") + 4, "en").map { it.label() })
        assertEquals("new/assets/dep/shaders/include/util.glsl", editor.information(source.indexOf("util.glsl"), "en")!!.destination().entry())
    }

    @Test fun postEffectCompletionChecksStageReferencesAndPairs() {
        put("pack.mcmeta", """{"pack":{"min_format":[97,1],"max_format":[97,1]}}""")
        put("assets/test/shaders/post/vertex.vsh", """
            #version 330
            layout(location=0) out vec2 uv;
            void main() { gl_Position = vec4(1.0); uv = vec2(0.0); }
        """.trimIndent())
        val fragment = """
            #version 330
            layout(location=0) in vec2 anotherName;
            layout(location=0) out vec4 color;
            void main() { color = vec4(anotherName, 0.0, 1.0); }
        """.trimIndent()
        val fragmentFile = put("assets/test/shaders/post/fragment.fsh", fragment)
        val effect = """
            {"targets":{"swap":{"clear_color":0}},"passes":[{
                "vertex_shader":"test:post/vertex",
                "fragment_shader":"test:post/fragment",
                "inputs":[{"sampler_name":"In","target":"minecraft:main"}],
                "output":"swap",
                "uniforms":{"Settings":[{"type":"vec2","value":[1,2]}]}
            }]}
        """.trimIndent()
        val file = put("assets/test/post_effect/demo.json", effect)
        assertEquals(emptyList(), open(file, effect).diagnostics())
        assertEquals(fragmentFile.toString(), open(file, effect).information(effect.indexOf("test:post/fragment"), "en")!!.destination().path())
        val incomplete = effect.replace("\"test:post/fragment\"", "\"test:post/\"")
        val offset = incomplete.indexOf("\"test:post/\"") + "\"test:post/".length
        assertEquals(listOf("test:post/fragment"), open(file, incomplete).completion(offset, "en").map { it.label() })
        val wrongStage = effect.replace("test:post/fragment", "test:post/vertex")
        assertTrue(open(file, wrongStage).diagnostics().any { it.message().contains("Missing fragment shader") })
        assertTrue(open(file, effect.replace("[1,2]", "[1]")).diagnostics().any { it.message().contains("Invalid value for vec2") })
        assertTrue(open(file, effect, mapOf(fragmentFile to fragment.replace("in vec2", "in vec3"))).diagnostics()
            .any { it.message().contains("interface type mismatch") })
    }

    @Test fun vanillaClientAcceptance() {
        val directory = System.getenv("MCFPP_SHADER_CLIENT_FIXTURES")
        assumeTrue(directory != null, "Set MCFPP_SHADER_CLIENT_FIXTURES to a directory with the four client jars")
        val errors = mutableListOf<String>()
        for (version in ShaderWorkspace.VERSIONS) {
            put("mcfpp.toml", "schema=1\nversion=\"$version\"\nassetsPath=\"$version/assets\"")
            val jar = Path.of(directory!!, "$version.jar")
            val directive = if (version == "26.3") "include" else "moj_import"
            val preview = "#version 150\n#$directive <minecraft:fog.glsl>\nvoid main() {}"
            val probe = root.resolve("$version/assets/test/shaders/core/probe.vsh")
            assertEquals(jar.toString(), open(probe, preview, client = jar)
                .information(preview.indexOf("fog.glsl"), "en")!!.destination().path())
            ZipFile(jar.toFile()).use { zip ->
                val entries = zip.entries().toList().filter {
                    !it.isDirectory && it.name.startsWith("assets/") &&
                        ShaderWorkspace.kind(it.name.removePrefix("assets/")) in setOf(
                            ShaderWorkspace.Kind.VERTEX, ShaderWorkspace.Kind.FRAGMENT,
                            ShaderWorkspace.Kind.INCLUDE, ShaderWorkspace.Kind.EFFECT)
                }
                for (entry in entries) {
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    val file = root.resolve("$version/${entry.name}")
                    val diagnostics = open(file, text, client = jar).diagnostics()
                    for (error in open(file, text).diagnostics()) {
                        errors += "$version offline ${entry.name}:${error.start()} ${error.message()}"
                    }
                    for (error in diagnostics) errors += "$version ${entry.name}:${error.start()} ${error.message()}"
                }
            }
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n", limit = 45))
    }
}
