import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.PluginOption
import com.tschuchort.compiletesting.SourceFile
import net.afanasev.sekret.Secret
import net.afanasev.sekret.kotlin.PLUGIN_ID
import net.afanasev.sekret.kotlin.SekretCommandLineProcessor
import net.afanasev.sekret.kotlin.SekretCompilerPluginRegistrar
import net.afanasev.sekret.kotlin.SekretOptions
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import test.MyAnnotation

@OptIn(ExperimentalCompilerApi::class)
class SekretPluginTest {

    private fun compile(
        source: String,
        vararg extraAnnotations: String,
        compilerArguments: List<String> = emptyList(),
    ): JvmCompilationResult {
        return KotlinCompilation().apply {
            kotlincArguments = compilerArguments
            sources = listOf(SourceFile.kotlin("main.kt", source.trimIndent()))
            commandLineProcessors = listOf(SekretCommandLineProcessor())
            compilerPluginRegistrars = listOf(SekretCompilerPluginRegistrar())
            inheritClassPath = true
            messageOutputStream = System.out
            pluginOptions = buildList {
                add(PluginOption(PLUGIN_ID, SekretOptions.KEY_ANNOTATIONS.toString(), Secret::class.qualifiedName!!))
                add(PluginOption(PLUGIN_ID, SekretOptions.KEY_ANNOTATIONS.toString(), MyAnnotation::class.qualifiedName!!))
                extraAnnotations.forEach {
                    add(PluginOption(PLUGIN_ID, SekretOptions.KEY_ANNOTATIONS.toString(), it))
                }
            }
        }.compile()
    }

    private fun JvmCompilationResult.invokeToString(className: String, vararg args: Any?): String {
        val klass = classLoader.loadClass(className)
        val constructor = klass.constructors.first()
        val instance = constructor.newInstance(*args)
        return instance.toString()
    }

    @Test
    fun `compilation succeeds`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            import test.MyAnnotation
            data class DataClass(
                @test.MyAnnotation("search", "replacement") val id: Int,
                @Secret val nameAnnotated: String,
                var publicVariable: String?,
                private var privateVariable: String?,
                private val privateVal: String?,
                val array1: IntArray,
                val array2: Array<String>,
                val list: List<String>,
            ) {
                var localPrimitve: Int = -1
                lateinit var localLateinit: Any
            }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(
            "DataClass(id=■■■, nameAnnotated=■■■, publicVariable=pub, privateVariable=null, privateVal=pv, " +
                "array1=[1, 2], array2=[a], list=[x])",
            result.invokeToString("DataClass", 42, "name", "pub", null, "pv", intArrayOf(1, 2), arrayOf("a"), listOf("x"))
        )
    }

    @Test
    fun `regex replacement is applied to non-CharSequence property`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class D(@test.MyAnnotation("(\\d)\\d*", "${'$'}1**") val n: Int, @Secret val s: String)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("D(n=1**, s=■■■)", result.invokeToString("D", 12345, "s"))
    }

    @Test
    fun `non-matching regex on non-CharSequence property is masked`() {
        val result = compile("""
            data class D(@test.MyAnnotation("(\\d)\\d*", "${'$'}1**") val n: Int)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("D(n=■■■)", result.invokeToString("D", -5))
    }

    @Test
    fun `null non-CharSequence property with regex prints null`() {
        val result = compile("""
            data class D(@test.MyAnnotation("(\\d)\\d*", "${'$'}1**") val n: Long?)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("D(n=null)", result.invokeToString("D", null))
        assertEquals("D(n=9**)", result.invokeToString("D", 987L))
    }

    @Test
    fun `regex replacement on String property is unchanged`() {
        val result = compile("""
            data class D(
                @test.MyAnnotation("(\\d{3})\\d+(\\d{2})", "${'$'}1****${'$'}2") val phone: String,
                @test.MyAnnotation("(\\d{3})\\d+(\\d{2})", "${'$'}1****${'$'}2") val other: String?,
            )
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("D(phone=123****45, other=null)", result.invokeToString("D", "12300000045", null))
        assertEquals("D(phone=■■■, other=■■■)", result.invokeToString("D", "root", "abc"))
    }

    @Test
    fun `regex replacement on value class property uses its toString`() {
        val result = compile("""
            @JvmInline value class Name(val value: String) {
                override fun toString(): String = "name:${'$'}value"
            }
            @JvmInline value class Id(val value: Long)
            data class D(
                @test.MyAnnotation("name:(\\w)\\w*", "${'$'}1***") val name: Name,
                @test.MyAnnotation("Id\\(value=(\\d)\\d*\\)", "${'$'}1***") val id: Id?,
            )
            fun render(): String = D(Name("john"), Id(123)).toString()
            fun renderNull(): String = D(Name("john"), null).toString()
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        val facade = result.classLoader.loadClass("MainKt")
        assertEquals("D(name=j***, id=1***)", facade.getMethod("render").invoke(null))
        assertEquals("D(name=j***, id=null)", facade.getMethod("renderNull").invoke(null))
    }

    @Test
    fun `annotated property is masked in toString`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class Credentials(val login: String, @Secret val password: String)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(
            "Credentials(login=admin, password=■■■)",
            result.invokeToString("Credentials", "admin", "secret123")
        )
    }

    @Test
    fun `unannotated properties are not masked`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class User(val name: String, @Secret val token: String)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        val output = result.invokeToString("User", "alice", "tok123")
        assertEquals("User(name=alice, token=■■■)", output)
    }

    @Test
    fun `class-level annotation masks entire toString`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @Secret data class SensitiveData(val a: String, val b: Int)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("SensitiveData(■■■)", result.invokeToString("SensitiveData", "value", 42))
    }

    @Test
    fun `custom mask is applied`() {
        val result = KotlinCompilation().apply {
            sources = listOf(SourceFile.kotlin("main.kt", """
                import net.afanasev.sekret.Secret
                data class Credentials(val login: String, @Secret val password: String)
            """.trimIndent()))
            commandLineProcessors = listOf(SekretCommandLineProcessor())
            compilerPluginRegistrars = listOf(SekretCompilerPluginRegistrar())
            inheritClassPath = true
            messageOutputStream = System.out
            pluginOptions = listOf(
                PluginOption(PLUGIN_ID, SekretOptions.KEY_ANNOTATIONS.toString(), Secret::class.qualifiedName!!),
                PluginOption(PLUGIN_ID, SekretOptions.KEY_MASK.toString(), "***"),
            )
        }.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(
            "Credentials(login=admin, password=***)",
            result.invokeToString("Credentials", "admin", "secret123")
        )
    }

    @Test
    fun `plugin disabled leaves toString unchanged`() {
        val result = KotlinCompilation().apply {
            sources = listOf(SourceFile.kotlin("main.kt", """
                import net.afanasev.sekret.Secret
                data class Credentials(val login: String, @Secret val password: String)
            """.trimIndent()))
            commandLineProcessors = listOf(SekretCommandLineProcessor())
            compilerPluginRegistrars = listOf(SekretCompilerPluginRegistrar())
            inheritClassPath = true
            messageOutputStream = System.out
            pluginOptions = listOf(
                PluginOption(PLUGIN_ID, SekretOptions.KEY_ANNOTATIONS.toString(), Secret::class.qualifiedName!!),
                PluginOption(PLUGIN_ID, SekretOptions.KEY_ENABLED.toString(), "false"),
            )
        }.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(
            "Credentials(login=admin, password=secret123)",
            result.invokeToString("Credentials", "admin", "secret123")
        )
    }

    @Test
    fun `toString overload does not prevent masking of generated toString`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class A(val u: String, @Secret val p: String) {
                fun toString(x: Int) = "x"
            }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("A(u=u, p=■■■)", result.invokeToString("A", "u", "pw"))
    }

    @Test
    fun `user-defined toString override is preserved`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class B(val u: String, @Secret val p: String) {
                override fun toString() = "custom"
            }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("custom", result.invokeToString("B", "u", "pw"))
    }

    @Test
    fun `class-level annotation with toString overload masks generated toString`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @Secret data class C(val u: String, val p: String) {
                fun toString(x: Int) = "x"
            }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("C(■■■)", result.invokeToString("C", "u", "pw"))
    }

    @Test
    fun `class-level annotation does not replace user-defined toString override`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @Secret data class D(val u: String, val p: String) {
                override fun toString() = "custom"
            }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("custom", result.invokeToString("D", "u", "pw"))
    }

    private fun JvmCompilationResult.render(function: String): Any? {
        return classLoader.loadClass("MainKt").getMethod(function).invoke(null)
    }

    @Test
    fun `annotated value class property is masked`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @JvmInline value class Password(@Secret val value: String)
            @JvmInline value class Pin(@Secret private val value: Int)
            @JvmInline value class Token(@field:Secret val value: String?)
            data class Login(val name: String, val password: Password, val token: Token?)
            fun direct(): String = Password("hunter2").toString()
            fun template(): String = "${'$'}{Password("hunter2")}"
            fun boxed(): String = listOf<Any>(Password("hunter2"), Pin(1234), Token(null)).toString()
            fun nested(): String = Login("admin", Password("hunter2"), Token("abc")).toString()
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("Password(value=■■■)", result.render("direct"))
        assertEquals("Password(value=■■■)", result.render("template"))
        assertEquals("[Password(value=■■■), Pin(value=■■■), Token(value=■■■)]", result.render("boxed"))
        assertEquals("Login(name=admin, password=Password(value=■■■), token=Token(value=■■■))", result.render("nested"))
    }

    @Test
    fun `class-level annotation masks value class`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @Secret @JvmInline value class Password(val value: String)
            fun direct(): String = Password("hunter2").toString()
            fun boxed(): String = (Password("hunter2") as Any).toString()
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("Password(■■■)", result.render("direct"))
        assertEquals("Password(■■■)", result.render("boxed"))
    }

    @Test
    fun `regex replacement is applied to value class property`() {
        val result = compile("""
            @JvmInline value class Phone(
                @test.MyAnnotation("(\\d{3})\\d+(\\d{2})", "${'$'}1****${'$'}2") private val value: String
            )
            @JvmInline value class Id(@test.MyAnnotation("(\\d)\\d*", "${'$'}1**") val value: Long?)
            fun matching(): String = Phone("12300000045").toString()
            fun nonMatching(): String = Phone("root").toString()
            fun number(): String = listOf<Any>(Id(987), Id(-5), Id(null)).toString()
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("Phone(value=123****45)", result.render("matching"))
        assertEquals("Phone(value=■■■)", result.render("nonMatching"))
        assertEquals("[Id(value=9**), Id(value=■■■), Id(value=null)]", result.render("number"))
    }

    @Test
    fun `value class toString is preserved when user-defined or not annotated`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @JvmInline value class Custom(@Secret val value: String) {
                override fun toString() = "custom"
            }
            @Secret @JvmInline value class CustomClass(val value: String) {
                override fun toString() = "custom"
            }
            @JvmInline value class Plain(val value: String)
            @JvmInline value class Overload(@Secret val value: String) {
                fun toString(x: Int) = "x"
            }
            fun render(): String = listOf<Any>(Custom("a"), CustomClass("b"), Plain("c"), Overload("d")).toString()
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("[custom, custom, Plain(value=c), Overload(value=■■■)]", result.render("render"))
    }

    @Test
    fun `annotated property of an experimental full value class is masked`() {
        val result = compile(
            """
            import net.afanasev.sekret.Secret
            value class Credentials(val login: String, @Secret val password: String)
            @Secret value class Token(val value: String, val expiresAt: Long)
            fun property(): String = Credentials("admin", "hunter2").toString()
            fun wholeClass(): String = Token("abc", 1).toString()
            """,
            compilerArguments = listOf("-XXLanguage:+FullValueClasses"),
        )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals("Credentials(login=admin, password=■■■)", result.render("property"))
        assertEquals("Token(■■■)", result.render("wholeClass"))
    }

    @Test
    fun `annotation on a regular class or its property is reported`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            @Secret class Token(val value: String)
            class Account(
                val login: String,
                @Secret val password: String,
                @test.MyAnnotation("a", "b") val pin: String,
            )
            interface Named { @Secret val name: String }
            class Outer { class Inner(@field:Secret val key: String) }
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(
            listOf(
                "main.kt:2 net.afanasev.sekret.Secret Token",
                "main.kt:5 net.afanasev.sekret.Secret Account.password",
                "main.kt:6 test.MyAnnotation Account.pin",
                "main.kt:8 net.afanasev.sekret.Secret Named.name",
                "main.kt:9 net.afanasev.sekret.Secret Inner.key",
            ),
            result.ignoredAnnotations()
        )
    }

    @Test
    fun `annotation that takes effect is not reported`() {
        val result = compile("""
            import net.afanasev.sekret.Secret
            data class Login(val name: String, @Secret val password: String)
            @Secret data class Session(val id: String)
            @JvmInline value class Password(@Secret val value: String)
            class Regular(val login: String)
        """)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode)
        assertEquals(emptyList<String>(), result.ignoredAnnotations())
    }

    /** Every "has no effect" warning as "file:line annotation target". */
    private fun JvmCompilationResult.ignoredAnnotations(): List<String> {
        return """(main\.kt:\d+):\d+:? (\S+) has no effect on (\S+)\. """.toRegex()
            .findAll(messages)
            .map { it.groupValues.drop(1).joinToString(" ") }
            .toList()
    }
}
