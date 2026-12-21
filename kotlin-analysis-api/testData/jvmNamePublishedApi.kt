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

// WITH_RUNTIME
// TEST PROCESSOR: GetJvmNameProcessor
// PROCESSOR INPUT: mainPkg.Repository, mainPkg.ImportAliased, mainPkg.PublishedContainer, mainPkg.WithCompanion.Companion, mainPkg.Base, mainPkg.WidenedDerived, mainPkg.ImplicitInternalDerived, mainPkg.PublishedOverride, mainPkg.InternalOverrideOfPublished, libPkg.LibRepository, libPkg.LibPublishedContainer, libPkg.LibBase, libPkg.LibWidenedDerived
// EXPECTED:
// mainPkg.Repository.fetch: fetch
// mainPkg.Repository.publishedFun: publishedFun
// mainPkg.Repository.publishedInline: publishedInline-NX33rqE
// mainPkg.Repository.regularInternal: regularInternal$main
// mainPkg.Repository.typeAliased: typeAliased
// mainPkg.Repository.get-publishedVal: getPublishedVal
// mainPkg.Repository.get-publishedVar: getPublishedVar
// mainPkg.Repository.set-publishedVar: setPublishedVar
// mainPkg.Repository.get-regularInternalVal: getRegularInternalVal$main
// mainPkg.ImportAliased.importAliased: importAliased
// mainPkg.PublishedContainer.nonPublishedMember: nonPublishedMember$main
// mainPkg.PublishedContainer.publishedMember: publishedMember
// mainPkg.PublishedContainer.get-nonPublishedVal: getNonPublishedVal$main
// mainPkg.PublishedContainer.get-publishedVal: getPublishedVal
// mainPkg.WithCompanion.Companion.compInternal: compInternal$main
// mainPkg.WithCompanion.Companion.compPublished: compPublished
// mainPkg.WithCompanion.Companion.get-compInternalVal: getCompInternalVal$main
// mainPkg.WithCompanion.Companion.get-compPublishedVal: getCompPublishedVal
// mainPkg.Base.baseFun: baseFun$main
// mainPkg.Base.publishedBaseFun: publishedBaseFun
// mainPkg.Base.get-baseVal: getBaseVal$main
// mainPkg.WidenedDerived.baseFun: baseFun
// mainPkg.WidenedDerived.get-baseVal: getBaseVal
// mainPkg.ImplicitInternalDerived.baseFun: baseFun$main
// mainPkg.ImplicitInternalDerived.get-baseVal: getBaseVal$main
// mainPkg.PublishedOverride.baseFun: baseFun
// mainPkg.InternalOverrideOfPublished.publishedBaseFun: publishedBaseFun$main
// libPkg.LibRepository.fetch: fetch
// libPkg.LibRepository.publishedFun: publishedFun
// libPkg.LibRepository.regularInternal: regularInternal$lib
// libPkg.LibRepository.get-publishedVal: getPublishedVal
// libPkg.LibRepository.get-publishedVar: getPublishedVar
// libPkg.LibRepository.set-publishedVar: setPublishedVar
// libPkg.LibRepository.get-regularInternalVal: getRegularInternalVal$lib
// libPkg.LibPublishedContainer.nonPublishedMember: nonPublishedMember$lib
// libPkg.LibPublishedContainer.publishedMember: publishedMember
// libPkg.LibPublishedContainer.get-nonPublishedVal: getNonPublishedVal$lib
// libPkg.LibPublishedContainer.get-publishedVal: getPublishedVal
// libPkg.LibBase.baseFun: baseFun$lib
// libPkg.LibBase.publishedBaseFun: publishedBaseFun
// libPkg.LibWidenedDerived.baseFun: baseFun
// libPkg.LibWidenedDerived.publishedBaseFun: publishedBaseFun$lib
// END

// MODULE: lib
// FILE: LibInput.kt
package libPkg

abstract class LibRepository {
    @PublishedApi internal abstract fun fetch(id: String): Int

    @PublishedApi internal fun publishedFun(): Int = 1

    @PublishedApi internal val publishedVal: Int = 1

    @PublishedApi internal var publishedVar: Int = 1

    internal fun regularInternal(): Int = 2

    internal val regularInternalVal: Int = 2
}

@PublishedApi
internal class LibPublishedContainer {
    internal fun nonPublishedMember(): Int = 1

    @PublishedApi internal fun publishedMember(): Int = 2

    internal val nonPublishedVal: Int = 1

    @PublishedApi internal val publishedVal: Int = 2
}

open class LibBase {
    internal open fun baseFun() {}

    @PublishedApi internal open fun publishedBaseFun() {}
}

class LibWidenedDerived : LibBase() {
    public override fun baseFun() {}

    internal override fun publishedBaseFun() {}
}

// MODULE: main(lib)
// FILE: MainInput.kt
package mainPkg

typealias PubApi = PublishedApi

@JvmInline value class InlineVal(val x: Int)

abstract class Repository {
    @PublishedApi internal abstract fun fetch(id: String): Int

    @PublishedApi internal fun publishedFun(): Int = 1

    @PublishedApi internal fun publishedInline(v: InlineVal): InlineVal = v

    @PublishedApi internal val publishedVal: Int = 1

    @PublishedApi internal var publishedVar: Int = 1

    @PubApi internal fun typeAliased(): Int = 3

    internal fun regularInternal(): Int = 4

    internal val regularInternalVal: Int = 4
}

@PublishedApi
internal class PublishedContainer {
    internal fun nonPublishedMember(): Int = 1

    @PublishedApi internal fun publishedMember(): Int = 2

    internal val nonPublishedVal: Int = 1

    @PublishedApi internal val publishedVal: Int = 2
}

class WithCompanion {
    companion object {
        @PublishedApi internal fun compPublished() {}

        internal fun compInternal() {}

        @PublishedApi internal val compPublishedVal: Int = 1

        internal val compInternalVal: Int = 1
    }
}

open class Base {
    internal open fun baseFun() {}

    internal open val baseVal: Int = 1

    @PublishedApi internal open fun publishedBaseFun() {}
}

open class WidenedDerived : Base() {
    public override fun baseFun() {}

    public override val baseVal: Int = 2
}

class ImplicitInternalDerived : Base() {
    override fun baseFun() {}

    override val baseVal: Int = 3
}

class PublishedOverride : Base() {
    @PublishedApi internal override fun baseFun() {}
}

class InternalOverrideOfPublished : Base() {
    internal override fun publishedBaseFun() {}
}

// FILE: AliasedInput.kt
package mainPkg

import kotlin.PublishedApi as PA

class ImportAliased {
    @PA internal fun importAliased(): Int = 2
}
