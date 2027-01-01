package org.qaqrevival.amr.unity

import org.qaqrevival.amr.unity.serialized.TypeTree
import org.qaqrevival.amr.unity.serialized.TypeTreeNode

/** Type trees with just the fields a test is about. */
internal abstract class TestTrees {
    /** `level type name`, with `*` before the type of an array and `!` before one that is padded after. */
    protected fun tree(text: String): () -> TypeTree = {
        val strings = java.io.ByteArrayOutputStream()
        fun put(value: String) = strings.size().also { strings.write(value.toByteArray() + 0) }
        TypeTree(text.trimIndent().lines().mapIndexed { i, line ->
            val (level, type, name) = line.split(' ')
            val plain = type.trimStart('*', '!').let { if (it.startsWith("unsigned")) it.replace('_', ' ') else it }
            val field = if (name == "image_data") "image data" else name
            TypeTreeNode(1, level.toInt(), if ('*' in type) 1 else 0, put(plain), put(field), -1, i, if ('!' in type) 0x4000 else 0, 0, plain, field)
        }, strings.toByteArray())
    }
    protected fun pointer(level: Int, name: String) = "$level PPtr<Object> $name\n${level + 1} int m_FileID\n${level + 1} SInt64 m_PathID"
    protected fun string(level: Int, name: String) = "$level string $name\n${level + 1} *!Array Array\n${level + 2} int size\n${level + 2} char data"
    protected fun vector(level: Int, name: String, element: String) = "$level vector $name\n${level + 1} *Array Array\n${level + 2} int size\n$element"
}
