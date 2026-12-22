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
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration

/** Reports the package name of every entry of the given enum classes. */
class EnumEntryPackageNameProcessor(
    val enumNames: List<String>,
    override val apiFeatures: ApiFeatures,
) : AbstractTestProcessor() {
    private val result: MutableList<String> = mutableListOf()

    override fun toResult(): List<String> = result

    override fun process(resolver: Resolver): List<KSAnnotated> {
        enumNames.forEach { enumName ->
            resolver
                .getClassDeclarationByName(enumName)!!
                .declarations
                .filterIsInstance<KSClassDeclaration>()
                .filter { it.classKind == ClassKind.ENUM_ENTRY }
                .forEach { entry ->
                    val name = entry.qualifiedName!!.asString()
                    val byName = resolver.getClassDeclarationByName(name)!!
                    result.add(
                        "$name ${entry.origin}: ${entry.packageName.asString()}, " +
                            "by name: ${byName.packageName.asString()}"
                    )
                }
        }
        return emptyList()
    }
}
