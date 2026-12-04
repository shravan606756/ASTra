package com.shravan.jcode_intelligence.dto.request;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Validator for {@link ValidChatRequestTarget} that binds blank-target errors to
 * {@code query} for standard chat modes and {@code callTarget} for {@link ChatMode#CALLS}.
 */
public class ChatRequestTargetValidator implements ConstraintValidator<ValidChatRequestTarget, ChatRequest> {

    @Override
    public boolean isValid(ChatRequest value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        boolean hasQuery = value.getQuery() != null && !value.getQuery().isBlank();
        if (value.getMode() == ChatMode.CALLS) {
            boolean hasCallTarget = value.getCallTarget() != null && !value.getCallTarget().isBlank();
            if (hasCallTarget || hasQuery) {
                return true;
            }
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate("Target symbol or query must not be blank")
                    .addPropertyNode("callTarget")
                    .addConstraintViolation();
            return false;
        }

        if (hasQuery) {
            return true;
        }
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(context.getDefaultConstraintMessageTemplate())
                .addPropertyNode("query")
                .addConstraintViolation();
        return false;
    }
}
