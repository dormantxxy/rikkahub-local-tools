package me.rerere.rikkahub.data.ai.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 受限的数学表达式解析器，只支持 x/y 两个变量和常用函数。
 * 不使用脚本引擎，输入长度受限；解析失败直接抛异常，渲染时显示错误。
 */
class PlotExpression private constructor(
    val source: String,
    private val root: Node,
) {
    fun evaluate(x: Double, y: Double): Double = root.eval(x, y)

    companion object {
        const val MAX_LENGTH = 512

        fun compile(input: String): PlotExpression {
            val source = input.trim()
            require(source.isNotEmpty()) { "表达式不能为空" }
            require(source.length <= MAX_LENGTH) { "表达式最长 $MAX_LENGTH 个字符" }
            var text = source
            val eq = text.indexOf('=')
            if (eq >= 0) text = text.substring(eq + 1).trim()
            require(text.isNotEmpty()) { "等号后面没有表达式" }
            val parser = Parser(text)
            val root = parser.parse()
            return PlotExpression(source, root)
        }
    }
}

private sealed interface Node {
    fun eval(x: Double, y: Double): Double
}

private data class Const(val value: Double) : Node {
    override fun eval(x: Double, y: Double) = value
}

private data object VarX : Node {
    override fun eval(x: Double, y: Double) = x
}

private data object VarY : Node {
    override fun eval(x: Double, y: Double) = y
}

private data class Neg(val value: Node) : Node {
    override fun eval(x: Double, y: Double) = -value.eval(x, y)
}

private data class Binary(val op: Char, val left: Node, val right: Node) : Node {
    override fun eval(x: Double, y: Double): Double {
        val a = left.eval(x, y)
        val b = right.eval(x, y)
        return when (op) {
            '+' -> a + b
            '-' -> a - b
            '*' -> a * b
            '/' -> a / b
            '%' -> a % b
            '^' -> a.pow(b)
            else -> Double.NaN
        }
    }
}

private data class Call(val name: String, val args: List<Node>) : Node {
    override fun eval(x: Double, y: Double): Double {
        val a = args.getOrNull(0)?.eval(x, y) ?: Double.NaN
        return when (name) {
            "sin" -> sin(a)
            "cos" -> cos(a)
            "tan" -> tan(a)
            "asin" -> asin(a)
            "acos" -> acos(a)
            "atan" -> atan(a)
            "sqrt" -> sqrt(a)
            "cbrt" -> cbrt(a)
            "abs" -> abs(a)
            "ln" -> ln(a)
            "log" -> log10(a)
            "exp" -> exp(a)
            "floor" -> floor(a)
            "ceil" -> ceil(a)
            else -> Double.NaN
        }
    }
}

private class Parser(private val text: String) {
    private var index = 0

    fun parse(): Node {
        val node = expression()
        skipSpace()
        require(index >= text.length) { "无法识别：${text.substring(index).take(12)}" }
        return node
    }

    private fun expression(): Node {
        var left = term()
        while (true) {
            skipSpace()
            val op = peek() ?: return left
            if (op != '+' && op != '-') return left
            index++
            left = Binary(op, left, term())
        }
    }

    private fun term(): Node {
        var left = unary()
        while (true) {
            skipSpace()
            val op = peek() ?: return left
            when {
                op == '*' || op == '/' || op == '%' -> {
                    index++
                    left = Binary(op, left, unary())
                }
                startsAtom() -> left = Binary('*', left, unary())
                else -> return left
            }
        }
    }

    private fun unary(): Node {
        skipSpace()
        return when (peek()) {
            '-' -> {
                index++
                Neg(unary())
            }
            '+' -> {
                index++
                unary()
            }
            else -> power()
        }
    }

    private fun power(): Node {
        val base = atom()
        skipSpace()
        if (peek() == '^') {
            index++
            return Binary('^', base, unary())
        }
        return base
    }

    private fun atom(): Node {
        skipSpace()
        val c = peek() ?: throw IllegalArgumentException("表达式不完整")
        if (c == '(') {
            index++
            val node = expression()
            skipSpace()
            require(peek() == ')') { "缺少右括号" }
            index++
            return node
        }
        if (c.isDigit() || c == '.') return Const(readNumber())
        if (c.isLetter()) {
            val name = readName()
            skipSpace()
            if (peek() == '(') {
                index++
                val args = mutableListOf<Node>()
                skipSpace()
                if (peek() != ')') {
                    while (true) {
                        args += expression()
                        skipSpace()
                        if (peek() == ',') {
                            index++
                            continue
                        }
                        break
                    }
                }
                require(peek() == ')') { "函数 $name 缺少右括号" }
                index++
                require(name in FUNCTIONS) { "不支持的函数：$name" }
                return Call(name, args)
            }
            return when (name) {
                "x" -> VarX
                "y" -> VarY
                "pi" -> Const(PI)
                "e" -> Const(kotlin.math.E)
                else -> throw IllegalArgumentException("不支持的变量：$name")
            }
        }
        throw IllegalArgumentException("无法识别字符：$c")
    }

    private fun startsAtom(): Boolean {
        val c = peek() ?: return false
        return c.isDigit() || c == '.' || c == '(' || c.isLetter()
    }

    private fun readNumber(): Double {
        val start = index
        var seenDot = false
        while (index < text.length) {
            val c = text[index]
            if (c.isDigit()) {
                index++
            } else if (c == '.' && !seenDot) {
                seenDot = true
                index++
            } else if ((c == 'e' || c == 'E') && index + 1 < text.length &&
                (text[index + 1].isDigit() || text[index + 1] == '+' || text[index + 1] == '-')
            ) {
                index++
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                while (index < text.length && text[index].isDigit()) index++
                break
            } else {
                break
            }
        }
        return text.substring(start, index).toDoubleOrNull()
            ?: throw IllegalArgumentException("数字格式错误：${text.substring(start, index)}")
    }

    private fun readName(): String {
        val start = index
        while (index < text.length && (text[index].isLetter() || text[index] == '_')) index++
        return text.substring(start, index)
    }

    private fun skipSpace() {
        while (index < text.length && text[index].isWhitespace()) index++
    }

    private fun peek(): Char? = text.getOrNull(index)

    private companion object {
        val FUNCTIONS = setOf(
            "sin", "cos", "tan", "asin", "acos", "atan", "sqrt", "cbrt",
            "abs", "ln", "log", "exp", "floor", "ceil",
        )
    }
}
