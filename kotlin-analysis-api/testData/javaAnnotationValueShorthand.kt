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

// TEST PROCESSOR: VarArgAnnotationApplicationProcessor
// PROCESSOR INPUT: lib.LibJavaAnnotated, JavaAnnotated
// EXPECTED:
// lib.LibJavaAnnotated: @Anno[value:lib, other:default]
// lib.LibJavaAnnotated: @JavaAnno[value:libJava, other:default]
// lib.LibJavaAnnotated: @Outer[value:@Anno[value:libNested, other:default], tag:outerDefault]
// JavaAnnotated: @Anno[value:x, other:default]
// JavaAnnotated: @JavaAnno[value:y, other:default]
// JavaAnnotated: @Outer[value:@Anno[value:nested, other:default], tag:outerDefault]
// JavaAnnotated: @SourceAnno[value:src, other:default]
// JavaAnnotated: @SourceJavaAnno[value:srcJava, other:default]
// JavaAnnotated: @SourceOuter[value:@SourceAnno[value:srcNested, other:default], tag:outerDefault]
// END
// MODULE: lib
// FILE: lib/Anno.kt
package lib

annotation class Anno(val other: String = "default", val value: String)
annotation class Outer(val tag: String = "outerDefault", val value: Anno)

// FILE: lib/JavaAnno.java
package lib;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface JavaAnno {
    String other() default "default";
    String value();
}

// FILE: lib/LibJavaAnnotated.java
package lib;

@Anno("lib")
@JavaAnno("libJava")
@Outer(@Anno("libNested"))
public class LibJavaAnnotated {}

// MODULE: main(lib)
// FILE: SourceAnno.kt
annotation class SourceAnno(val other: String = "default", val value: String)
annotation class SourceOuter(val tag: String = "outerDefault", val value: SourceAnno)

// FILE: SourceJavaAnno.java
public @interface SourceJavaAnno {
    String other() default "default";
    String value();
}

// FILE: JavaAnnotated.java
import lib.Anno;
import lib.JavaAnno;
import lib.Outer;

@Anno("x")
@JavaAnno("y")
@Outer(@Anno("nested"))
@SourceAnno("src")
@SourceJavaAnno("srcJava")
@SourceOuter(@SourceAnno("srcNested"))
class JavaAnnotated {}
