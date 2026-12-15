package com.exmikupro.mio.semantic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MioSemanticModelTest {
    @Test
    fun `解析函数签名和作用域符号`() {
        val source = """
            waza calculate(value: float64) -> float64 {
                kaku outer: int64 = 1;
                moshi (hai) {
                    kaku inner = value;
                    inner;
                }
            }
        """.trimIndent()
        val model = MioSemanticModel.parse(source)
        val offset = source.lastIndexOf("inner;")
        val visible = model.visibleSymbols(offset).associateBy { it.name }

        assertEquals("float64", visible.getValue("value").type)
        assertEquals("int64", visible.getValue("outer").type)
        assertTrue("inner" in visible)
        assertEquals("calculate(value: float64) -> float64", model.topLevelSymbols().single().presentation)
    }

    @Test
    fun `内层声明遮蔽外层同名变量`() {
        val source = """
            waza example(value: int64) -> int64 {
                kaku item: int64 = value;
                moshi (hai) {
                    kaku item: float64 = 1.0;
                    kaesu int64(item);
                }
                kaesu item;
            }
        """.trimIndent()
        val model = MioSemanticModel.parse(source)

        assertEquals("float64", model.visibleSymbols(source.indexOf("int64(item)")).first { it.name == "item" }.type)
        assertEquals("int64", model.visibleSymbols(source.lastIndexOf("item;")).first { it.name == "item" }.type)
    }

    @Test
    fun `仅标记 koukai 声明为包导出`() {
        val model = MioSemanticModel.parse(
            """
                koukai waza visible(value: int64) -> int64 { kaesu value; }
                waza hidden() -> unit { kaesu; }
                koukai teisu answer: int64 = 42;
                koukai kata Box { value: int64; }
                koukai sentaku Choice { Some(int64); None; }
            """.trimIndent(),
        )

        assertTrue(model.topLevelSymbols().first { it.name == "visible" }.exported)
        assertFalse(model.topLevelSymbols().first { it.name == "hidden" }.exported)
        assertEquals(listOf("value"), model.topLevelSymbols().first { it.name == "Box" }.members.map { it.name })
        assertEquals(listOf("Some", "None"), model.topLevelSymbols().first { it.name == "Choice" }.members.map { it.name })
    }

    @Test
    fun `容忍 Unicode 内容和不完整源码`() {
        val source = "waza show(value: string) -> unit { kaku text = \"日本語🍡\"; /* 未完成"
        val model = MioSemanticModel.parse(source)

        assertTrue(model.symbols.any { it.name == "show" })
        assertTrue(model.symbols.any { it.name == "text" })
        assertTrue(model.isInComment(source.length))
    }

    @Test
    fun `拒绝越界和物理 Bunko 导入路径`() {
        assertTrue(isValidImportPath("kiso/math"))
        assertFalse(isValidImportPath("bunko/kiso/math"))
        assertFalse(isValidImportPath("../math"))
        assertFalse(isValidImportPath("kiso/../math"))
        assertFalse(isValidImportPath("/kiso/math"))
    }
    @Test(timeout = 15000)
    fun `large documented declarations keep precise scopes and binary lookups`() {
        val count = 2400
        val source = documentedSource(count)
        val model = MioSemanticModel.parse(source)
        assertTrue(source.count { it == '\n' } > 5000)
        assertEquals(count, model.topLevelSymbols().size)
        val locals = model.symbols.filter { it.kind == MioSymbolKind.VARIABLE }
        for (index in 0 until count) {
            val fn = model.topLevelSymbols()[index]
            val local = locals[index]
            assertEquals("documentation $index", fn.documentation)
            assertEquals("local $index", local.documentation)
            assertEquals('{', source[local.scopeStart - 1])
            assertEquals('}', source[local.scopeEnd])
            assertEquals("value$index", model.lexemeAt(local.declarationOffset)?.text)
            assertEquals("// local $index", model.lexemeAt(source.lastIndexOf("// local ", local.declarationOffset))?.text)
        }
        assertEquals(model.lexemes.last(), model.lexemeAt(source.length))
        assertEquals(null, model.lexemeAt(-1))
        assertEquals(null, model.lexemeAt(source.length + 1))
    }

    @Test(timeout = 15000)
    fun `parse and lookups scale for incomplete and documented files`() {
        val small = documentedSource(800) + incompleteSource(800)
        val large = documentedSource(3200) + incompleteSource(3200)
        val clock = java.lang.management.ManagementFactory.getThreadMXBean()
        fun now() = if (clock.isCurrentThreadCpuTimeSupported && clock.isThreadCpuTimeEnabled)
            clock.currentThreadCpuTime else System.nanoTime()
        fun sample(source: String): Long {
            val start = now()
            val model = MioSemanticModel.parse(source)
            for (symbol in model.symbols) {
                check(model.lexemeAt(symbol.declarationOffset)?.text == symbol.name)
            }
            return now() - start
        }
        repeat(4) { sample(small); sample(large) }
        val samples = List(4) { sample(small) to sample(large) }
        val smallTime = samples.minOf { it.first }
        val largeTime = samples.minOf { it.second }
        assertTrue("4× source size took ${largeTime / 1_000_000} ms vs ${smallTime / 1_000_000} ms",
            largeTime < smallTime * 8 + 8_000_000)
    }

    private fun documentedSource(count: Int) = buildString {
        repeat(count) { i ->
            append("// documentation $i\nkoukai waza f$i(n: int64) -> int64 {\n")
            append("// local $i\nkaku value$i = n;\nkaesu value$i;\n}\n")
        }
    }

    private fun incompleteSource(count: Int) = buildString {
        repeat(count) { i -> append("kaku incomplete$i\nwaza unfinished$i(\n") }
    }
}
