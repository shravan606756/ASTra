package com.shravan.jcode_intelligence.dto.request;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a {@link ChatRequest} supplies a non-blank {@code query} (or {@code callTarget}
 * when {@link ChatMode#CALLS} is selected) and binds violations directly to the relevant property node.
 */
@Documented
@Constraint(validatedBy = ChatRequestTargetValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidChatRequestTarget {
    String message() default "Query must not be blank";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
