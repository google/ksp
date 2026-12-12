/*
 * Copyright 2023 Google LLC
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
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

package com.google.devtools.ksp.impl

import com.google.devtools.ksp.impl.symbol.kotlin.separateQualifierAndName
import com.intellij.util.containers.MultiMap
import org.jetbrains.kotlin.incremental.LookupSymbol
import org.jetbrains.kotlin.incremental.LookupTrackerImpl
import org.jetbrains.kotlin.incremental.components.LookupTracker
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind

class DualLookupTracker : LookupTracker {
    val symbolTracker = LookupTrackerImpl(LookupTracker.DO_NOTHING)
    val classTracker = LookupTrackerImpl(LookupTracker.DO_NOTHING)
    val packageLookups: MultiMap<LookupSymbol, String> = MultiMap.createSet()

    private var prevPkgFilePath: String = ""
    private var prevPkgScope: String = ""
    private var prevPkgName: String = ""

    override val requiresPosition: Boolean
        get() = symbolTracker.requiresPosition || classTracker.requiresPosition

    override fun record(filePath: String, position: Position, scopeFqName: String, scopeKind: ScopeKind, name: String) {
        symbolTracker.record(filePath, position, scopeFqName, scopeKind, name)
        when (scopeKind) {
            ScopeKind.CLASSIFIER -> {
                val (outerScope, className) = separateQualifierAndName(scopeFqName)
                // DO NOT USE: ScopeKind is meaningless
                classTracker.record(filePath, position, outerScope, scopeKind, className)
            }
            ScopeKind.PACKAGE -> {
                if (name != prevPkgName || scopeFqName != prevPkgScope || filePath != prevPkgFilePath) {
                    prevPkgName = name
                    prevPkgScope = scopeFqName
                    prevPkgFilePath = filePath
                    packageLookups.putValue(LookupSymbol(name, scopeFqName), filePath)
                }
            }
        }
    }

    override fun clear() {
        // Do not clear symbolTracker, classTracker, or packageLookups.
        // LookupTracker.clear() is called in repeatAnalysisIfNeeded, but we need records across all rounds.
    }
}
