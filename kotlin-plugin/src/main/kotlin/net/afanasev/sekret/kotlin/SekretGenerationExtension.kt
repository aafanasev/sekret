@file:OptIn(UnsafeDuringIrConstructionAPI::class)

package net.afanasev.sekret.kotlin

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstKind
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.addArgument
import org.jetbrains.kotlin.ir.expressions.impl.IrStringConcatenationImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isArray
import org.jetbrains.kotlin.ir.types.isSubtypeOfClass
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.util.OperatorNameConventions


class SekretGenerationExtension(
    private val annotations: Set<FqName>,
    private val mask: String,
    private val messageCollector: MessageCollector,
) : IrGenerationExtension {

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        moduleFragment.transformChildrenVoid(ToStringTransformer(pluginContext, annotations, mask, messageCollector))
    }

    private class ToStringTransformer(
        private val pluginContext: IrPluginContext,
        private val annotations: Set<FqName>,
        private val mask: String,
        val messageCollector: MessageCollector,
    ) : IrElementTransformerVoid() {
        val usedGroupRegex = "(\\$(\\d+))".toRegex()
        val regexClassId = ClassId.topLevel(FqName(Regex::class.qualifiedName!!))
        val regexConstructor = pluginContext.referenceConstructors(regexClassId)
            .firstOrNull {
                val parameters = it.owner.parameters.filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }
                parameters.size == 1
                    && parameters.first().type.classFqName == FqName(String::class.qualifiedName!!)
            }
        val regexMatchesFunction = pluginContext.referenceFunctions(CallableId(regexClassId, Name.identifier("matches")))
            .firstOrNull { it.owner.parameters.filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }.size == 1 }
        val regexReplaceFunction = pluginContext.referenceFunctions(CallableId(regexClassId, Name.identifier("replace")))
            .firstOrNull {
                val parameters = it.owner.parameters.filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }
                parameters.size == 2
                    && parameters[0].type == pluginContext.irBuiltIns.charSequenceClass.defaultType
                    && parameters[1].type == pluginContext.irBuiltIns.stringType
            }

        init {
            if (regexConstructor == null) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Replace functionality is DISABLED : Unable to find  constructor having exactly 1 argument ${regexClassId.asFqNameString()}"
                )
            }
            if (regexMatchesFunction == null) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Replace functionality is DISABLED : Unable to find 'Regexp.matches' "
                )
            }
            if (regexReplaceFunction == null) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Replace functionality is DISABLED : Unable to find 'Regexp.replace' "
                )
            }
        }

        override fun visitClass(declaration: IrClass): IrStatement {
            if (declaration.isData || declaration.isValue) {
                if (isClassMarkedAsSecret(declaration)) {
                    findToStringFunction(declaration)?.let {
                        maskToStringFunction(it, declaration)
                    }
                } else if (isAnyPropertyMarkedAsSecret(declaration)) {
                    findToStringFunction(declaration)?.let {
                        maskPropertiesInToStringFunction(it, declaration)
                    }
                }
            } else {
                warnAboutIgnoredAnnotations(declaration)
            }

            return super.visitClass(declaration)
        }

        /** The annotation has no effect in other classes, as they have no generated `toString()` to rewrite. */
        private fun warnAboutIgnoredAnnotations(kclass: IrClass) {
            annotations.firstOrNull { kclass.hasAnnotation(it) }?.let {
                reportIgnoredAnnotation(it, kclass.name.asString(), kclass)
            }
            kclass.properties.forEach { property ->
                getSecretAnnotation(property)?.let {
                    reportIgnoredAnnotation(it.type.classFqName, "${kclass.name}.${property.name}", property)
                }
            }
        }

        private fun reportIgnoredAnnotation(annotation: FqName?, target: String, declaration: IrDeclaration) {
            val entry = declaration.file.fileEntry
            messageCollector.report(
                CompilerMessageSeverity.WARNING,
                "$annotation has no effect on $target. " +
                    "Only the generated toString() of data classes and value classes is masked.",
                CompilerMessageLocation.create(
                    entry.name,
                    entry.getLineNumber(declaration.startOffset) + 1,
                    entry.getColumnNumber(declaration.startOffset) + 1,
                    null,
                )
            )
        }

        private fun isClassMarkedAsSecret(kclass: IrClass): Boolean {
            return annotations.any { annotation ->
                kclass.hasAnnotation(annotation)
            }
        }

        private fun isAnyPropertyMarkedAsSecret(kclass: IrClass): Boolean {
            return annotations.any { annotation ->
                kclass.properties.any { property ->
                    property.hasAnnotation(annotation) || property.backingField?.hasAnnotation(annotation) ?: false
                }
            }
        }

        private fun findToStringFunction(kclass: IrClass): IrSimpleFunction? {
            // Only rewrite the compiler-generated `toString()`. A user-defined override (#64) or an
            // overload such as `toString(x: Int)` (#96) must not be picked up.
            return kclass.functions.find {
                it.name == OperatorNameConventions.TO_STRING
                    && it.origin.name in GENERATED_MEMBER_ORIGINS
                    && it.nonDispatchParameters.isEmpty()
            }
        }

        private fun maskToStringFunction(toStringFunction: IrSimpleFunction, irClass: IrClass) {
            val builder = DeclarationIrBuilder(pluginContext, toStringFunction.symbol)
            toStringFunction.body = builder.irBlockBody {
                +irReturn(irString(irClass.name.toString() + "(" + mask + ")"))
            }
        }

        private fun maskPropertiesInToStringFunction(toStringFunction: IrSimpleFunction, irClass: IrClass) {
            val constructor = irClass.constructors.first { it.isPrimary }
            val parameters = mutableSetOf<Name>()
            val properties = mutableListOf<IrProperty>()

            constructor.parameters.filter { it.kind == IrParameterKind.Regular || it.kind == IrParameterKind.Context }.forEach { parameter ->
                parameters.add(parameter.name)
            }

            irClass.properties.forEach { property ->
                if (parameters.contains(property.name)) {
                    properties.add(property)
                }
            }

            val builder = DeclarationIrBuilder(pluginContext, toStringFunction.symbol)
            toStringFunction.body = builder.irBlockBody {
                +irReturn(
                    irConcat().apply {
                        addArgument(irString(irClass.name.asString() + "("))
                        properties.onEachIndexed { index, property ->
                            addArgument(irString(property.name.asString() + "="))
                            val annotation = getSecretAnnotation(property)
                            if (annotation != null) {
                                val replacement = findReplacement(annotation, irClass, property)
                                if (replacement != null) {
                                    replaceByRegexp(replacement, toStringFunction, property, this)
                                } else {
                                    addArgument(irString(mask))
                                }
                            } else {
                                val propertyGetter = builder.irCall(property.getter!!.symbol).apply {
                                    dispatchReceiver = irGet(toStringFunction.dispatchReceiverParameter!!)
                                }
                                if (isArray(property)) {
                                    addArgument(builder.irCall(pluginContext.irBuiltIns.dataClassArrayMemberToStringSymbol).apply {
                                        arguments[0] = propertyGetter
                                    })
                                } else {
                                    addArgument(propertyGetter)
                                }
                            }

                            if (index < properties.size - 1) {
                                addArgument(irString(", "))
                            }
                        }
                        addArgument(irString(")"))
                    }
                )
            }
        }

        private fun findReplacement(
            annotation: IrConstructorCall,
            classContainedProperty: IrClass,
            annotatedProperty: IrProperty
        ): Replacement? {
            if (regexConstructor == null
                || regexMatchesFunction == null
                || regexReplaceFunction == null
            ) {
                // did not "load" kotlin.text.Regex class and its functions
                return null
            }

            if (annotation.arguments.size != 2) {
                return null
            }

            val searchRegex = getValueArgument(annotation, "search")?.value as? String
            val replacement = getValueArgument(annotation, "replacement")?.value as? String
            if (searchRegex == null || replacement == null) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Unable to apply ${annotation.type.classFqName} to ${classContainedProperty.name}.${annotatedProperty.name}." +
                        "Annotation must have search and replacement attributes." +
                        " Some of them is missing. search =  $searchRegex, replacement = $replacement  "
                )
                return null
            }
            val toRegex = searchRegex
            val availableRegexpGroups = (1..toRegex.toPattern().matcher("").groupCount()).toSet()
            val referencedRegexpGroups = usedGroupRegex
                .findAll(replacement)
                .map { it.groupValues[2] }
                .mapNotNull { it.toIntOrNull() }
                .toSet()
            // in  case @SomeAnnotation(search="No groups search",replacement="$0")
            if (referencedRegexpGroups.contains(0)) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Unable to apply ${annotation.type.classFqName} to ${classContainedProperty.name}.${annotatedProperty.name}." +
                        "Replacement [${replacement}] referenced to $0  which represents original unmasked value. For security reasons " +
                        "value  will be replaced by default mask "
                )
                return null
            }

            val unknownGroups = referencedRegexpGroups - availableRegexpGroups
            // in  case @SomeAnnotation(search="No groups search",replacement="$1-***-$2")
            if (unknownGroups.isNotEmpty()) {
                messageCollector.report(
                    CompilerMessageSeverity.WARNING,
                    "Unable to apply ${annotation.type.classFqName} to ${classContainedProperty.name}.${annotatedProperty.name}." +
                        "Replacement [${replacement}] referenced to groups (${unknownGroups}) that does not exists  in search [${searchRegex}]. " +
                        "Value  will be replaced by default mask "
                )
                return null
            }
            return Replacement(searchRegex, replacement)
        }

        private fun getValueArgument(annotation: IrConstructorCall, name: String): IrConst? {
            @Suppress("UNCHECKED_CAST")
            val argument = annotation.getArgumentsWithIr().firstOrNull { (parameter, _) -> parameter.name.asString() == name }?.second
            return (argument as? IrConst)?.takeIf { it.kind == IrConstKind.String }
        }

        private fun IrBlockBodyBuilder.replaceByRegexp(
            replacement: Replacement,
            toStringFunction: IrSimpleFunction,
            property: IrProperty,
            irStringConcatenationImpl: IrStringConcatenationImpl
        ) {
            checkNotNull(regexConstructor)
            checkNotNull(regexMatchesFunction)
            checkNotNull(regexReplaceFunction)

            // val regexp = Regexp("myRegexp")
            val regexVar = irTemporary(irCall(regexConstructor).apply {
                arguments[0] = irString(replacement.searchRegexp)
            })

            // val value = annotatedProperty (read once)
            val valueVar = irTemporary(irCall(property.getter!!.symbol).apply {
                dispatchReceiver = irGet(toStringFunction.dispatchReceiverParameter!!)
            })

            // Regex functions accept CharSequence. Any other type (Int, value classes, data classes, ...)
            // is converted to its String representation first, otherwise it fails at runtime with
            // ClassCastException (issue #97).
            fun stringValue(): IrExpression = when {
                valueVar.type.isSubtypeOfClass(context.irBuiltIns.charSequenceClass) -> irGet(valueVar)
                isArray(property) -> irCall(context.irBuiltIns.dataClassArrayMemberToStringSymbol).apply {
                    arguments[0] = irGet(valueVar)
                }
                // String concatenation lowering takes care of primitives, boxing and value classes
                else -> irConcat().apply { addArgument(irGet(valueVar)) }
            }

            // { val str = annotatedProperty /* or "$annotatedProperty" */; if (regexp.matches(str)) ... }
            val regexpExpression = irBlock(resultType = context.irBuiltIns.stringType) {
                val strVar = irTemporary(stringValue())

                // regexp.matches(str)
                val matchesCall = irCall(regexMatchesFunction).apply {
                    dispatchReceiver = irGet(regexVar)
                    arguments[1] = irGet(strVar)
                }

                // regexp.replace(str, replacement)
                val replaceCall = irCall(regexReplaceFunction).apply {
                    dispatchReceiver = irGet(regexVar)
                    arguments[1] = irGet(strVar)
                    arguments[2] = irString(replacement.replacementString)
                }

                +irIfThenElse(
                    context.irBuiltIns.stringType,
                    matchesCall,
                    replaceCall,
                    irString(mask)
                )
            }

            /**
             * val masked = if (value == null) "null"
             * else if (regexp.matches(str)) {
             *     regexp.replace(str, replacement)
             * }
             * else {
             *   ***
             * }
             */

            val nonNullExpression = irIfThenElse(
                context.irBuiltIns.stringType,
                irEqualsNull(irGet(valueVar)),
                irString("null"),
                regexpExpression
            )

            irStringConcatenationImpl.addArgument(nonNullExpression)
        }

        private fun getSecretAnnotation(property: IrProperty) = annotations.firstNotNullOfOrNull {
            when {
                property.hasAnnotation(it) -> property.getAnnotation(it)
                property.backingField?.hasAnnotation(it) == true -> property.backingField?.getAnnotation(it) ?: throw IllegalStateException("Should never happen")
                else -> null
            }
        }

        private fun isArray(property: IrProperty): Boolean {
            val type = property.backingField?.type ?: return false
            return type.isArray() || type.isPrimitiveArray()
        }
    }
}

/**
 * Origins of the members that the compiler generates for data and value classes. They are compared
 * by name because the constants for value classes were renamed in Kotlin 2.4.20, and referring to
 * one that is missing would crash the compiler for users of another 2.4 release.
 */
private val GENERATED_MEMBER_ORIGINS = setOf(
    "GENERATED_DATA_CLASS_MEMBER",
    // Kotlin 2.4.20
    "GENERATED_INLINE_CLASS_MEMBER",
    "GENERATED_FULL_VALUE_CLASS_MEMBER",
    // Kotlin 2.4.0 and 2.4.10
    "GENERATED_SINGLE_FIELD_VALUE_CLASS_MEMBER",
    "GENERATED_MULTI_FIELD_VALUE_CLASS_MEMBER",
)

internal data class Replacement(
    val searchRegexp: String,
    val replacementString: String,
)
