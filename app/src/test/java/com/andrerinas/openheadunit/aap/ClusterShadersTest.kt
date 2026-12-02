package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The copy's shaders are compiled by the car's driver only, at run time: a word GLSL ES 1.00
 * reserves stops a shader compiling there, and its pass then draws nothing. In 2.2.8-beta19 to
 * beta22 a variable named "half" took the cluster map's rounded corners and edge fade away (#86).
 */
class ClusterShadersTest {

    /** GLSL ES 1.00, section 3.6: the keywords reserved for future use. */
    private val reserved = setOf(
        "asm", "class", "union", "enum", "typedef", "template", "this", "packed", "goto", "switch", "default",
        "inline", "noinline", "volatile", "public", "static", "extern", "external", "interface", "flat",
        "long", "short", "double", "half", "fixed", "unsigned", "superp", "input", "output",
        "hvec2", "hvec3", "hvec4", "dvec2", "dvec3", "dvec4", "fvec2", "fvec3", "fvec4",
        "sampler1D", "sampler3D", "sampler1DShadow", "sampler2DShadow", "sampler2DRect", "sampler3DRect",
        "sampler2DRectShadow", "sizeof", "cast", "namespace", "using",
    )

    /** The words of a shader, its preprocessor lines and comments left out. */
    private fun words(source: String): List<String> {
        val code = source.lines().filterNot { it.trim().startsWith("#") }.joinToString("\n")
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//.*"), "")
        return Regex("[A-Za-z_][A-Za-z0-9_]*").findAll(code).map { it.value }.toList()
    }

    /** Reserved keywords, and names with two underscores in a row, which the language also keeps. */
    private fun refused(source: String): List<String> = words(source).filter { it in reserved || "__" in it }

    @Test fun `no shader uses a word GLSL ES reserves`() {
        assertEquals(6, ClusterShaders.ALL.size)
        for ((name, source) in ClusterShaders.ALL) {
            assertEquals("$name uses words the car's driver refuses", emptyList<String>(), refused(source))
        }
    }

    @Test fun `the check sees the word that took the corners away`() {
        assertEquals(listOf("half", "half", "half"), refused(
            """
            vec2 half = uRect.zw * 0.5; // the half size
            vec2 q = abs(gl_FragCoord.xy - uRect.xy - half) - (half - vec2(uRadius));
            """
        ))
    }

    /** A fragment shader has no default float precision in GLSL ES: without one it does not compile. */
    @Test fun `every fragment shader states its float precision`() {
        val fragments = ClusterShaders.ALL.filterValues { "gl_FragColor" in it }
        assertEquals(setOf("LABEL_FRAGMENT", "CORNER_FRAGMENT", "FRAGMENT"), fragments.keys)
        for ((name, source) in fragments) {
            assertTrue(name, Regex("precision\\s+(lowp|mediump|highp)\\s+float\\s*;").containsMatchIn(source))
        }
    }
}
