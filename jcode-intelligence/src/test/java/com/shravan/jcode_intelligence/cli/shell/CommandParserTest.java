package com.shravan.jcode_intelligence.cli.shell;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CommandParserTest {

    private final CommandParser parser = new CommandParser();

    @Test
    @DisplayName("Preserves quoted --path <value> and --path=<value> with spaces as single arguments")
    void testQuotedPathArgumentsWithSpaces() {
        ParsedCommand spaceArg = parser.parse("enrich my-repo --path \"/opt/my repos/sample app\"");
        assertEquals("enrich", spaceArg.command());
        assertEquals(List.of("my-repo", "--path", "/opt/my repos/sample app"), spaceArg.args());

        ParsedCommand eqDoubleQuoted = parser.parse("enrich my-repo --path=\"/opt/my repos/sample app\"");
        assertEquals("enrich", eqDoubleQuoted.command());
        assertEquals(List.of("my-repo", "--path=/opt/my repos/sample app"), eqDoubleQuoted.args());

        ParsedCommand eqSingleQuoted = parser.parse("enrich --path='/Users/dev name/repo dir' my-repo");
        assertEquals("enrich", eqSingleQuoted.command());
        assertEquals(List.of("--path=/Users/dev name/repo dir", "my-repo"), eqSingleQuoted.args());

        ParsedCommand winQuoted = parser.parse("enrich my-repo --path \"C:\\Projects\\My App\\src\"");
        assertEquals("enrich", winQuoted.command());
        assertEquals(List.of("my-repo", "--path", "C:\\Projects\\My App\\src"), winQuoted.args());
    }

    @Test
    @DisplayName("Preserves unquoted paths without spaces and standard whitespace-separated commands")
    void testUnquotedArgumentsUnchanged() {
        ParsedCommand unquoted = parser.parse("enrich   my-repo   --path   /opt/repos/app");
        assertEquals("enrich", unquoted.command());
        assertEquals(List.of("my-repo", "--path", "/opt/repos/app"), unquoted.args());

        ParsedCommand unquotedEq = parser.parse("ENRICH --path=/opt/repos/app my-repo");
        assertEquals("enrich", unquotedEq.command());
        assertEquals(List.of("--path=/opt/repos/app", "my-repo"), unquotedEq.args());
    }
    @Test
    void preservesApostrophesInUnquotedPathsAndRepositoryIds() {
        assertEquals(List.of("--path=/opt/O'Brien", "my-repo"),
                parser.parse("enrich --path=/opt/O'Brien my-repo").args());
        assertEquals(List.of("--path", "/opt/O'Brien", "owner's-repo"),
                parser.parse("enrich --path /opt/O'Brien owner's-repo").args());
    }

}
