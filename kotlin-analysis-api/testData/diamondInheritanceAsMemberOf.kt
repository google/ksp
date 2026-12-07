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

// TEST PROCESSOR: DiamondAsMemberOfProcessor
// EXPECTED:
// entry: Int
// END

// FILE: main.kt

interface T00<S> {
    fun entry(): S
}
interface L01a<S> : T00<S>;  interface L01b<S> : T00<S>
interface L02a<S> : L01a<S>, L01b<S>;  interface L02b<S> : L01a<S>, L01b<S>
interface L03a<S> : L02a<S>, L02b<S>;  interface L03b<S> : L02a<S>, L02b<S>
interface L04a<S> : L03a<S>, L03b<S>;  interface L04b<S> : L03a<S>, L03b<S>
interface L05a<S> : L04a<S>, L04b<S>;  interface L05b<S> : L04a<S>, L04b<S>
interface L06a<S> : L05a<S>, L05b<S>;  interface L06b<S> : L05a<S>, L05b<S>
interface L07a<S> : L06a<S>, L06b<S>;  interface L07b<S> : L06a<S>, L06b<S>
interface L08a<S> : L07a<S>, L07b<S>;  interface L08b<S> : L07a<S>, L07b<S>
interface L09a<S> : L08a<S>, L08b<S>;  interface L09b<S> : L08a<S>, L08b<S>
interface L10a<S> : L09a<S>, L09b<S>;  interface L10b<S> : L09a<S>, L09b<S>
interface L11a<S> : L10a<S>, L10b<S>;  interface L11b<S> : L10a<S>, L10b<S>
interface L12a<S> : L11a<S>, L11b<S>;  interface L12b<S> : L11a<S>, L11b<S>
interface L13a<S> : L12a<S>, L12b<S>;  interface L13b<S> : L12a<S>, L12b<S>
interface L14a<S> : L13a<S>, L13b<S>;  interface L14b<S> : L13a<S>, L13b<S>
interface L15a<S> : L14a<S>, L14b<S>;  interface L15b<S> : L14a<S>, L14b<S>
interface L16a<S> : L15a<S>, L15b<S>;  interface L16b<S> : L15a<S>, L15b<S>
interface L17a<S> : L16a<S>, L16b<S>;  interface L17b<S> : L16a<S>, L16b<S>
interface L18a<S> : L17a<S>, L17b<S>;  interface L18b<S> : L17a<S>, L17b<S>
interface L19a<S> : L18a<S>, L18b<S>;  interface L19b<S> : L18a<S>, L18b<S>
interface L20a<S> : L19a<S>, L19b<S>;  interface L20b<S> : L19a<S>, L19b<S>
interface L21a<S> : L20a<S>, L20b<S>;  interface L21b<S> : L20a<S>, L20b<S>
interface L22a<S> : L21a<S>, L21b<S>;  interface L22b<S> : L21a<S>, L21b<S>
interface L23a<S> : L22a<S>, L22b<S>;  interface L23b<S> : L22a<S>, L22b<S>
interface L24a<S> : L23a<S>, L23b<S>;  interface L24b<S> : L23a<S>, L23b<S>
interface L25a<S> : L24a<S>, L24b<S>;  interface L25b<S> : L24a<S>, L24b<S>
interface L26a<S> : L25a<S>, L25b<S>;  interface L26b<S> : L25a<S>, L25b<S>
interface L27a<S> : L26a<S>, L26b<S>;  interface L27b<S> : L26a<S>, L26b<S>
interface L28a<S> : L27a<S>, L27b<S>;  interface L28b<S> : L27a<S>, L27b<S>
interface L29a<S> : L28a<S>, L28b<S>;  interface L29b<S> : L28a<S>, L28b<S>
interface L30a<S> : L29a<S>, L29b<S>;  interface L30b<S> : L29a<S>, L29b<S>

abstract class Leaf : L30a<Int>, L30b<Int>

