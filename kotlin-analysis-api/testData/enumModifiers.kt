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

// TEST PROCESSOR: EnumModifierProcessor
// PROCESSOR INPUT: MyLibEnum, MySrcEnum, MyLibEnum.ONE, MySrcEnum.FOUR, JavaLib.ENTRY, JavaSrc.ENTRY
// EXPECTED:
// JavaLib.ENTRY: [FINAL, JAVA_STATIC, PUBLIC]
// JavaSrc.ENTRY: [FINAL, JAVA_STATIC, PUBLIC]
// MyLibEnum.ONE: [FINAL, PUBLIC]
// MyLibEnum: [ENUM, FINAL, PUBLIC]
// MySrcEnum.FOUR: []
// MySrcEnum: [ENUM]
// END

// MODULE: lib
// FILE: MyLibEnum.kt

enum class MyLibEnum {
    ONE,
    TWO,
    THREE
}

// FILE: JavaLib.java
public enum JavaLib { ENTRY }

// MODULE: main(lib)
// FILE: MySrcEnum.kt

enum class MySrcEnum {
    FOUR,
    FIVE,
    SIX
}

// FILE: JavaSrc.java
public enum JavaSrc { ENTRY }
