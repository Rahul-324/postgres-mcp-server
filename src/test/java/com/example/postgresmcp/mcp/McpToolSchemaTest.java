package com.example.postgresmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.method.tool.utils.McpJsonSchemaGenerator;

/**
 * Generates the input schema of every @McpTool the same way Spring AI does at startup.
 * <p>
 * Guards against a Boot 3.5 / Spring AI 2.1 incompatibility: a tool parameter or nested record component
 * without @McpToolParam makes Spring AI call org.springframework.core.Nullness (Spring Framework 7 only),
 * and the server fails to start with NoClassDefFoundError.
 */
class McpToolSchemaTest {

    private static List<Method> toolMethods() {
        return Arrays.stream(PostgresMcpComponent.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(McpTool.class))
                .toList();
    }

    @Test
    void exposesExpectedTools() {
        assertThat(toolMethods()).extracting(m -> m.getAnnotation(McpTool.class).name())
                .containsExactlyInAnyOrder("list_schemas", "list_tables", "describe_table", "select_rows",
                        "explain_query", "table_stats", "run_readonly_query");
    }

    @Test
    void everyToolSchemaGeneratesOnThisSpringVersion() {
        for (Method method : toolMethods()) {
            assertThatCode(() -> McpJsonSchemaGenerator.generateForMethodInput(method))
                    .as("input schema for %s", method.getName())
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void selectRowsSchemaDescribesNestedFilters() throws Exception {
        Method selectRows = toolMethods().stream().filter(m -> m.getName().equals("selectRows")).findFirst().orElseThrow();
        String schema = McpJsonSchemaGenerator.generateForMethodInput(selectRows);
        String compact = schema.replaceAll("\\s+", "");
        assertThat(schema).contains("\"filters\"", "\"orderBy\"", "\"op\"", "\"direction\"", "IS NOT NULL");
        assertThat(compact).contains("\"required\":[\"table\"]")       // top level: only table is required
                .contains("\"required\":[\"column\",\"op\"]")           // each filter needs column and op
                .doesNotContain("\"value\":{\"type\":\"string\"");      // numbers and booleans are accepted too
    }

    @Test
    void filterValueAcceptsAnyScalar() throws Exception {
        Method selectRows = toolMethods().stream().filter(m -> m.getName().equals("selectRows")).findFirst().orElseThrow();
        String compact = McpJsonSchemaGenerator.generateForMethodInput(selectRows).replaceAll("\\s+", "");
        int valueAt = compact.indexOf("\"value\":{");
        assertThat(valueAt).isPositive();
        String valueSchema = compact.substring(valueAt, compact.indexOf('}', valueAt) + 1);
        assertThat(valueSchema).doesNotContain("\"type\":\"string\"").doesNotContain("\"type\":\"object\"");
    }
}
