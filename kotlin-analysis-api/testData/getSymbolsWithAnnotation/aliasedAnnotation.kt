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

// TEST PROCESSOR: GetSymbolsWithAnnotationProcessor
// PROCESSOR INPUT: Anno, pkg.PkgAlias, pkg.ChainedPkgAlias
// EXPECTED:
// Anno: ChainedClass
// Anno: ExplicitImportClass
// Anno: MyClass
// Anno: OtherFileClass
// Anno: StarImportClass
// pkg.ChainedPkgAlias: ChainedClass
// pkg.ChainedPkgAlias: ExplicitImportClass
// pkg.ChainedPkgAlias: MyClass
// pkg.ChainedPkgAlias: OtherFileClass
// pkg.ChainedPkgAlias: StarImportClass
// pkg.PkgAlias: ChainedClass
// pkg.PkgAlias: ExplicitImportClass
// pkg.PkgAlias: MyClass
// pkg.PkgAlias: OtherFileClass
// pkg.PkgAlias: StarImportClass
// END

// FILE: Anno.kt

annotation class Anno

// FILE: MyClass.kt

typealias A = Anno

@A
class MyClass

// FILE: OtherFileAlias.kt

typealias OtherFileAlias = Anno

// FILE: OtherFileClass.kt

@OtherFileAlias
class OtherFileClass

// FILE: pkg/PkgAlias.kt
package pkg

import Anno

typealias PkgAlias = Anno
typealias ChainedPkgAlias = PkgAlias

// FILE: ExplicitImportClass.kt

import pkg.PkgAlias

@PkgAlias
class ExplicitImportClass

// FILE: StarImportClass.kt

import pkg.*

@PkgAlias
class StarImportClass

// FILE: ChainedAlias.kt

typealias Chained1 = Anno
typealias Chained2 = Chained1

@Chained2
class ChainedClass
