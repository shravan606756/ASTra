package com.shravan.jcode_intelligence.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.util.regex.Pattern;

/**
 * Configuration bean for PGVector vector store naming and schema conventions.
 *
 * <p>Centralizes PostgreSQL target schema and table resolution to ensure consistent
 * data routing between embedding bulk writers and SQL retrieval lookup queries.
 */
@Configuration
public class VectorStoreConfig {

    private static final Pattern SAFE_SQL_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    /** Target table name for PGVector persistence and retrieval. */
    @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}")
    private String tableName = "vector_store";

    /** Target schema name for PGVector persistence and retrieval. */
    @Value("${spring.ai.vectorstore.pgvector.schema-name:public}")
    private String schemaName = "public";

    public VectorStoreConfig() {
    }

    public VectorStoreConfig(String schemaName, String tableName) {
        this.schemaName = schemaName;
        this.tableName = tableName;
    }

    public String getTableName() {
        return tableName;
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public String getSchemaName() {
        return schemaName;
    }

    public void setSchemaName(String schemaName) {
        this.schemaName = schemaName;
    }

    /**
     * Resolves and returns the validated, fully qualified PGVector table identifier in {@code schema.table} format.
     * Rejects invalid or null SQL identifiers, falling back safely to {@code public.vector_store}.
     *
     * @return fully qualified table identifier
     */
    public String getQualifiedTableName() {
        String s = (schemaName != null && SAFE_SQL_IDENTIFIER.matcher(schemaName).matches()) ? schemaName : "public";
        String t = (tableName != null && SAFE_SQL_IDENTIFIER.matcher(tableName).matches()) ? tableName : "vector_store";
        return s + "." + t;
    }
}
