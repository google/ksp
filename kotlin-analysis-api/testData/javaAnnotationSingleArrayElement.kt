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
// PROCESSOR INPUT: lib.LibJavaAnnotated, JavaAnnotated, JavaAnnotatedDefault, KotlinAnnotatedDefault
// EXPECTED:
// lib.LibJavaAnnotated: @KotlinAnno[values:[a]]
// lib.LibJavaAnnotated: @JavaAnno[values:[b]]
// lib.LibJavaAnnotated: @JavaValueAnno[value:[v]]
// lib.LibJavaAnnotated: @VarargAnno[items:[va]]
// lib.LibJavaAnnotated: @PrimAnno[nums:[1]]
// lib.LibJavaAnnotated: @Outer[nested:[@Nested[value:n]]]
// lib.LibJavaAnnotated: @JavaDefaultAnno[values:[libDefault]]
// JavaAnnotated: @KotlinAnno[values:[a]]
// JavaAnnotated: @JavaAnno[values:[b]]
// JavaAnnotated: @JavaValueAnno[value:[v]]
// JavaAnnotated: @VarargAnno[items:[va]]
// JavaAnnotated: @PrimAnno[nums:[1]]
// JavaAnnotated: @Outer[nested:[@Nested[value:n]]]
// JavaAnnotated: @SourceKotlinAnno[values:[sa]]
// JavaAnnotated: @SourceJavaAnno[values:[sb]]
// JavaAnnotated: @SourceOuter[nested:[@SourceNested[value:sn]]]
// JavaAnnotatedDefault: @SourceJavaDefaultAnno[values:[c], nested:[@SourceNested[value:d]]]
// KotlinAnnotatedDefault: @SourceJavaDefaultAnno[values:[c], nested:[@SourceNested[value:d]]]
// END
// MODULE: lib
// FILE: lib/Annos.kt
package lib

annotation class KotlinAnno(val values: Array<String>)
annotation class VarargAnno(vararg val items: String)
annotation class PrimAnno(val nums: IntArray)
annotation class Nested(val value: String)
annotation class Outer(val nested: Array<Nested>)

// FILE: lib/JavaAnno.java
package lib;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface JavaAnno {
    String[] values();
}

// FILE: lib/JavaValueAnno.java
package lib;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface JavaValueAnno {
    String[] value();
}

// FILE: lib/JavaDefaultAnno.java
package lib;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface JavaDefaultAnno {
    String[] values() default "libDefault";
}

// FILE: lib/LibJavaAnnotated.java
package lib;

@KotlinAnno(values = "a")
@JavaAnno(values = "b")
@JavaValueAnno("v")
@VarargAnno(items = "va")
@PrimAnno(nums = 1)
@Outer(nested = @Nested("n"))
@JavaDefaultAnno
public class LibJavaAnnotated {}

// MODULE: main(lib)
// FILE: SourceAnnos.kt
annotation class SourceKotlinAnno(val values: Array<String>)
annotation class SourceNested(val value: String)
annotation class SourceOuter(val nested: Array<SourceNested>)

@SourceJavaDefaultAnno
class KotlinAnnotatedDefault

// FILE: SourceJavaAnno.java
public @interface SourceJavaAnno {
    String[] values();
}

// FILE: SourceJavaDefaultAnno.java
public @interface SourceJavaDefaultAnno {
    String[] values() default "c";
    SourceNested[] nested() default @SourceNested("d");
}

// FILE: JavaAnnotated.java
import lib.JavaAnno;
import lib.JavaValueAnno;
import lib.KotlinAnno;
import lib.Nested;
import lib.Outer;
import lib.PrimAnno;
import lib.VarargAnno;

@KotlinAnno(values = "a")
@JavaAnno(values = "b")
@JavaValueAnno("v")
@VarargAnno(items = "va")
@PrimAnno(nums = 1)
@Outer(nested = @Nested("n"))
@SourceKotlinAnno(values = "sa")
@SourceJavaAnno(values = "sb")
@SourceOuter(nested = @SourceNested("sn"))
class JavaAnnotated {}

// FILE: JavaAnnotatedDefault.java
@SourceJavaDefaultAnno
class JavaAnnotatedDefault {}
