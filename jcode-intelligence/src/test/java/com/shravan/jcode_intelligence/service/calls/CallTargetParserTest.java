package com.shravan.jcode_intelligence.service.calls;

import com.shravan.jcode_intelligence.model.calls.CallTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CallTargetParserTest {

    @Test
    @DisplayName("Unqualified execute and execute() parse identically as unconstrained method targets")
    void testMethodAndEmptyParensParity() {
        CallTarget plain = CallTargetParser.parse("execute");
        CallTarget parens = CallTargetParser.parse("execute()");

        assertEquals(CallTarget.TargetKind.METHOD, plain.kind());
        assertEquals("execute", plain.methodName());
        assertNull(plain.parameterTypes());
        assertFalse(plain.hasExplicitSignature());
        assertEquals("execute()", plain.displayTarget());

        assertEquals(plain.kind(), parens.kind());
        assertEquals(plain.methodName(), parens.methodName());
        assertEquals(plain.parameterTypes(), parens.parameterTypes());
        assertEquals(plain.displayTarget(), parens.displayTarget());
    }

    @Test
    @DisplayName("Explicit signatures parse void and multi-parameter overloads")
    void testExplicitSignatures() {
        CallTarget zeroArg = CallTargetParser.parse("execute(void)");
        assertEquals(CallTarget.TargetKind.METHOD, zeroArg.kind());
        assertEquals("execute", zeroArg.methodName());
        assertTrue(zeroArg.hasExplicitSignature());
        assertEquals(List.of(), zeroArg.parameterTypes());
        assertEquals("execute(void)", zeroArg.displayTarget());

        CallTarget twoArg = CallTargetParser.parse("execute(BackupJob, ProcessHolder)");
        assertEquals(CallTarget.TargetKind.METHOD, twoArg.kind());
        assertEquals("execute", twoArg.methodName());
        assertEquals(List.of("BackupJob", "ProcessHolder"), twoArg.parameterTypes());
        assertEquals("execute(BackupJob, ProcessHolder)", twoArg.displayTarget());
    }

    @Test
    @DisplayName("Qualified method targets preserve owner type, method name, and optional signature")
    void testQualifiedMethodTargets() {
        CallTarget qualified = CallTargetParser.parse("BackupStrategy.execute");
        assertEquals(CallTarget.TargetKind.QUALIFIED_METHOD, qualified.kind());
        assertEquals("BackupStrategy", qualified.ownerType());
        assertEquals("execute", qualified.methodName());
        assertNull(qualified.parameterTypes());

        CallTarget fqnSig = CallTargetParser.parse("com.example.BackupStrategy.execute(BackupJob, com.example.ProcessHolder)");
        assertEquals(CallTarget.TargetKind.QUALIFIED_METHOD, fqnSig.kind());
        assertEquals("com.example.BackupStrategy", fqnSig.ownerType());
        assertEquals("execute", fqnSig.methodName());
        assertEquals(List.of("BackupJob", "com.example.ProcessHolder"), fqnSig.parameterTypes());
    }

    @Test
    @DisplayName("Method references and constructor references parse into METHOD_REFERENCE targets")
    void testMethodReferences() {
        CallTarget methodRef = CallTargetParser.parse("BackupStrategy::execute");
        assertEquals(CallTarget.TargetKind.METHOD_REFERENCE, methodRef.kind());
        assertEquals("BackupStrategy", methodRef.ownerType());
        assertEquals("execute", methodRef.methodName());
        assertEquals("BackupStrategy::execute", methodRef.displayTarget());

        CallTarget ctorRef = CallTargetParser.parse("com.example.BackupJob::new");
        assertEquals(CallTarget.TargetKind.METHOD_REFERENCE, ctorRef.kind());
        assertEquals("com.example.BackupJob", ctorRef.ownerType());
        assertEquals("<init>", ctorRef.methodName());
        assertEquals("com.example.BackupJob::new", ctorRef.displayTarget());
    }

    @Test
    @DisplayName("PascalCase simple and dotted type names parse as TYPE targets")
    void testTypeTargets() {
        CallTarget simpleType = CallTargetParser.parse("ThreadPoolTaskExecutor");
        assertEquals(CallTarget.TargetKind.TYPE, simpleType.kind());
        assertEquals("ThreadPoolTaskExecutor", simpleType.ownerType());
        assertNull(simpleType.methodName());

        CallTarget fqnType = CallTargetParser.parse("org.example.AsyncConfig");
        assertEquals(CallTarget.TargetKind.TYPE, fqnType.kind());
        assertEquals("org.example.AsyncConfig", fqnType.ownerType());
        assertNull(fqnType.methodName());
    }

    @Test
    @DisplayName("Malformed and prose targets throw actionable IllegalArgumentException")
    void testInvalidTargets() {
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse(null));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("AsyncConfig.java"));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("who calls execute"));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("execute("));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("execute(,)"));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("BackupStrategy::execute(Job)"));
        assertThrows(IllegalArgumentException.class, () -> CallTargetParser.parse("strategy.execute"));
    }
}
