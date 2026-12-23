// SPDX-License-Identifier: Apache-2.0
package com.android.internal.annotations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** The platform's marker for code that is visible only for tests (compile-only here, see stubs/build.gradle.kts). */
@Retention(RetentionPolicy.SOURCE)
public @interface VisibleForTesting {
    enum Visibility {
        PROTECTED,
        PACKAGE,
        PRIVATE
    }

    Visibility visibility() default Visibility.PRIVATE;
}
