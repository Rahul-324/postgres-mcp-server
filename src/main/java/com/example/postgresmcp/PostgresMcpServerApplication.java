package com.example.postgresmcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * STDIO MCP server exposing a read-only view of a PostgreSQL database.
 * <p>
 * stdout carries the MCP JSON-RPC stream, so this application must never print to the console:
 * the web server and banner are disabled and all logging goes to logs/mcp-server.log
 * (see application.yml).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PostgresMcpServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(PostgresMcpServerApplication.class, args);
    }
}
