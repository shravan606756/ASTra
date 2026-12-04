package com.shravan.jcode_intelligence.model.calls;

/**
 * Categorizes indexed call sites, method references, hierarchy entries, and Spring usages.
 */
public enum CallKind {
    METHOD_CALL,
    INTERFACE_CALL,
    CONSTRUCTOR_CALL,
    METHOD_REFERENCE,
    UNRESOLVED_CALL,
    UNRESOLVED_METHOD_REFERENCE,
    BEAN_FACTORY_DEFINITION,
    DI_INJECTION,
    ASYNC_ANNOTATION_REFERENCE,
    TYPE_HIERARCHY
}
