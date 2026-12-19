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

// TEST PROCESSOR: EnumEntryPackageNameProcessor
// PROCESSOR INPUT: com.example.lib.LibEnum, com.example.lib.Outer.NestedLibEnum, com.example.lib.JavaLibEnum, com.example.SrcEnum, com.example.JavaSrcEnum
// EXPECTED:
// com.example.lib.LibEnum.ONE KOTLIN_LIB: com.example.lib, by name: com.example.lib
// com.example.lib.Outer.NestedLibEnum.TWO KOTLIN_LIB: com.example.lib, by name: com.example.lib
// com.example.lib.JavaLibEnum.THREE JAVA_LIB: com.example.lib, by name: com.example.lib
// com.example.SrcEnum.FOUR KOTLIN: com.example, by name: com.example
// com.example.JavaSrcEnum.FIVE JAVA: com.example, by name: com.example
// END

// MODULE: lib
// FILE: LibEnum.kt
package com.example.lib

enum class LibEnum {
    ONE
}

class Outer {
    enum class NestedLibEnum {
        TWO
    }
}

// FILE: com/example/lib/JavaLibEnum.java
package com.example.lib;

public enum JavaLibEnum {
    THREE
}

// MODULE: main(lib)
// FILE: SrcEnum.kt
package com.example

enum class SrcEnum {
    FOUR
}

// FILE: com/example/JavaSrcEnum.java
package com.example;

public enum JavaSrcEnum {
    FIVE
}
