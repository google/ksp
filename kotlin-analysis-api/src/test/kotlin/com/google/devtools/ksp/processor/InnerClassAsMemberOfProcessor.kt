/*
 * Copyright 2026 Google LLC
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.devtools.ksp.processor

import com.google.devtools.ksp.ApiFeatures
import com.google.devtools.ksp.getClassDeclarationByName
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunction
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Nullability

class InnerClassAsMemberOfProcessor(
    override val apiFeatures: ApiFeatures
) : AbstractTestProcessor() {
    private val results = mutableListOf<String>()

    override fun toResult(): List<String> = results

    override fun process(resolver: Resolver): List<KSAnnotated> {
        listOf(
            "outerStringRef",
            "outerNullableRef",
            "boundedStarRef",
            "outerInnerGenericRef",
            "deepInnerRef",
            "javaInnerRef",
            "javaInnerGenericRef",
            "nestedRef",
            "midLeafRef",
        ).forEach { holderName ->
            val containing = resolver.getTopLevelPropertyType(holderName)
            recordMembers(holderName, containing.declaration as KSClassDeclaration, containing)
        }

        val boxInnerRef = resolver.getTopLevelPropertyType("boxInnerRef")
        recordMembers("boxInnerRef.Box", resolver.getClassDeclarationByName("Box")!!, boxInnerRef)

        val baseInner = resolver.getClassDeclarationByName("BaseOuter.BaseInner")!!
        val subInnerRef = resolver.getTopLevelPropertyType("subInnerRef")
        recordMembers("subInnerRef.BaseInner", baseInner, subInnerRef)

        val concreteSubInnerRef = resolver.getTopLevelPropertyType("concreteSubInnerRef")
        recordMembers("concreteSubInnerRef.BaseInner", baseInner, concreteSubInnerRef)

        val outerBaseInner = resolver.getClassDeclarationByName("Outer.BaseInner")!!
        val derivedInnerRef = resolver.getTopLevelPropertyType("derivedInnerRef")
        recordMembers("derivedInnerRef.BaseInner", outerBaseInner, derivedInnerRef)

        return emptyList()
    }

    private fun Resolver.getTopLevelPropertyType(name: String): KSType =
        getNewFiles()
            .flatMap { it.declarations }
            .filterIsInstance<KSPropertyDeclaration>()
            .single { it.simpleName.asString() == name }
            .type
            .resolve()

    private fun recordMembers(label: String, owner: KSClassDeclaration, containing: KSType) {
        owner.getDeclaredProperties()
            .sortedBy { it.simpleName.asString() }
            .forEach { prop ->
                results.add("$label.${prop.simpleName.asString()}: ${prop.asMemberOf(containing).format()}")
            }
        owner.getDeclaredFunctions()
            .filterNot { it.isConstructor() }
            .sortedBy { it.simpleName.asString() }
            .forEach { fn ->
                results.add("$label.${fn.simpleName.asString()}: ${fn.asMemberOf(containing).format()}")
            }
    }

    private fun KSType.format(): String {
        if (isError) {
            return "<ERROR: $this>"
        }
        val base = declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()
        val nullabilitySuffix = when (nullability) {
            Nullability.NULLABLE -> "?"
            Nullability.NOT_NULL -> ""
            Nullability.PLATFORM -> "!"
        }
        val argsSuffix = if (arguments.isEmpty()) {
            ""
        } else {
            arguments.joinToString(separator = ", ", prefix = "<", postfix = ">") { arg ->
                arg.type?.resolve()?.format() ?: "*"
            }
        }
        return "$base$argsSuffix$nullabilitySuffix"
    }

    private fun KSFunction.format(): String {
        val typeParamsPrefix = if (typeParameters.isEmpty()) {
            ""
        } else {
            typeParameters.joinToString(separator = ", ", prefix = "<", postfix = ">") { tp ->
                val boundsText = tp.bounds.joinToString(", ") { it.resolve().format() }
                if (boundsText.isEmpty()) tp.name.asString() else "${tp.name.asString()}: $boundsText"
            }
        }
        val receiverPrefix = extensionReceiverType?.let { "${it.format()}." } ?: ""
        val params = parameterTypes.joinToString(", ") { it?.format() ?: "<null>" }
        val ret = returnType?.format() ?: "<null>"
        return "$typeParamsPrefix$receiverPrefix($params) -> $ret"
    }
}
