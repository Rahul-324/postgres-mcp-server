-- =====================================================================
-- postgres-mcp-server demo database (same content as docker/init.sql)
-- Manual setup, as a superuser:
--   psql -U postgres -c "CREATE DATABASE mcp_demo;"
--   psql -U postgres -d mcp_demo -f src/main/resources/schema-and-seed.sql
-- Not executed by the application (it connects read-only).
-- =====================================================================
-- ---------- Schemas ----------
CREATE SCHEMA IF NOT EXISTS reporting;
CREATE SCHEMA IF NOT EXISTS internal;

COMMENT ON SCHEMA public    IS 'Core sales data: customers and their orders';
COMMENT ON SCHEMA reporting IS 'Read-only reporting views';
COMMENT ON SCHEMA internal  IS 'Internal bookkeeping; not exposed to the MCP server';

-- ---------- Tables ----------
CREATE TABLE customers (
    id          SERIAL PRIMARY KEY,
    full_name   VARCHAR(120) NOT NULL,
    email       VARCHAR(160) NOT NULL UNIQUE,
    city        VARCHAR(80),
    country     VARCHAR(80)  NOT NULL DEFAULT 'India',
    created_at  TIMESTAMP    NOT NULL DEFAULT NOW()
);

CREATE TABLE orders (
    id            SERIAL PRIMARY KEY,
    customer_id   INTEGER       NOT NULL REFERENCES customers (id) ON DELETE CASCADE,
    order_date    DATE          NOT NULL DEFAULT CURRENT_DATE,
    status        VARCHAR(20)   NOT NULL CHECK (status IN ('PENDING', 'SHIPPED', 'DELIVERED', 'CANCELLED')),
    total_amount  NUMERIC(12,2) NOT NULL CHECK (total_amount >= 0),
    product_name  VARCHAR(120)  NOT NULL,
    quantity      INTEGER       NOT NULL CHECK (quantity > 0)
);

CREATE INDEX idx_orders_customer_id ON orders (customer_id);
CREATE INDEX idx_orders_order_date  ON orders (order_date);

CREATE TABLE internal.audit_log (
    id         SERIAL PRIMARY KEY,
    event      TEXT      NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

-- ---------- Comments ----------
COMMENT ON TABLE  customers              IS 'People who have placed at least one order';
COMMENT ON COLUMN customers.full_name    IS 'Customer display name';
COMMENT ON COLUMN customers.email        IS 'Unique contact email';
COMMENT ON COLUMN customers.country      IS 'Billing country';
COMMENT ON TABLE  orders                 IS 'One row per order line placed by a customer';
COMMENT ON COLUMN orders.status          IS 'PENDING, SHIPPED, DELIVERED or CANCELLED';
COMMENT ON COLUMN orders.total_amount    IS 'Order value in INR, after discounts';
COMMENT ON COLUMN orders.customer_id     IS 'Customer who placed the order';

-- ---------- Seed data ----------
INSERT INTO customers (full_name, email, city, country) VALUES
    ('Aarav Sharma',   'aarav.sharma@example.com',   'Mumbai',    'India'),
    ('Priya Patel',    'priya.patel@example.com',    'Ahmedabad', 'India'),
    ('Rohan Mehta',    'rohan.mehta@example.com',    'Bengaluru', 'India'),
    ('Sneha Iyer',     'sneha.iyer@example.com',     'Chennai',   'India'),
    ('Vikram Singh',   'vikram.singh@example.com',   'Delhi',     'India'),
    ('Emma Johnson',   'emma.johnson@example.com',   'London',    'United Kingdom'),
    ('Liam Brown',     'liam.brown@example.com',     'New York',  'United States'),
    ('Sofia Rossi',    'sofia.rossi@example.com',    NULL,        'Italy');

INSERT INTO orders (customer_id, order_date, status, total_amount, product_name, quantity) VALUES
    (1, '2026-09-02', 'DELIVERED', 2499.00,  'Wireless Mouse',              2),
    (1, '2026-10-15', 'SHIPPED',   58999.00, 'Laptop Pro 14',               1),
    (2, '2026-09-20', 'DELIVERED', 1299.50,  'USB-C Hub',                   1),
    (2, '2026-11-01', 'PENDING',   3499.00,  'Mechanical Keyboard',         1),
    (3, '2026-08-11', 'DELIVERED', 15999.00, 'Noise Cancelling Headphones', 1),
    (3, '2026-10-30', 'CANCELLED', 799.00,   'Phone Case',                  1),
    (4, '2026-11-05', 'SHIPPED',   24999.00, '27" Monitor',                 1),
    (5, '2026-07-19', 'DELIVERED', 4599.00,  'Smart Watch Band',            3),
    (5, '2026-11-18', 'PENDING',   899.00,   'HDMI Cable',                  2),
    (6, '2026-09-28', 'DELIVERED', 12999.00, 'Bluetooth Speaker',           1),
    (7, '2026-10-09', 'SHIPPED',   74999.00, 'Tablet Air',                  1),
    (8, '2026-11-22', 'PENDING',   2199.00,  'Webcam HD',                   1);

INSERT INTO internal.audit_log (event) VALUES ('database seeded');

-- ---------- Views ----------
CREATE VIEW customer_order_summary AS
SELECT c.id                                 AS customer_id,
       c.full_name,
       c.country,
       COUNT(o.id)                          AS order_count,
       COALESCE(SUM(o.total_amount), 0)     AS total_spent,
       MAX(o.order_date)                    AS last_order_date
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id AND o.status <> 'CANCELLED'
GROUP BY c.id, c.full_name, c.country;

COMMENT ON VIEW customer_order_summary IS 'Per-customer order count and spend, excluding cancelled orders';

CREATE VIEW reporting.monthly_revenue AS
SELECT date_trunc('month', order_date)::date AS month,
       COUNT(*)                               AS orders,
       SUM(total_amount)                      AS revenue
FROM public.orders
WHERE status <> 'CANCELLED'
GROUP BY 1;

COMMENT ON VIEW reporting.monthly_revenue IS 'Revenue per calendar month, excluding cancelled orders';

ANALYZE;

-- ---------- Read-only role for the MCP server ----------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'mcp_readonly') THEN
        CREATE ROLE mcp_readonly WITH LOGIN PASSWORD 'mcp_secret_pass';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO mcp_readonly', current_database());
END
$$;

-- Defence in depth: sessions for this role default to read-only transactions and slow queries are cut off.
ALTER ROLE mcp_readonly SET default_transaction_read_only = on;
ALTER ROLE mcp_readonly SET statement_timeout = '10s';

GRANT USAGE ON SCHEMA public, reporting TO mcp_readonly;
GRANT SELECT ON ALL TABLES IN SCHEMA public, reporting TO mcp_readonly;
ALTER DEFAULT PRIVILEGES IN SCHEMA public    GRANT SELECT ON TABLES TO mcp_readonly;
ALTER DEFAULT PRIVILEGES IN SCHEMA reporting GRANT SELECT ON TABLES TO mcp_readonly;

-- Nothing writable, and no access to the internal schema.
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON ALL TABLES IN SCHEMA public, reporting FROM mcp_readonly;
REVOKE CREATE ON SCHEMA public FROM mcp_readonly;
REVOKE ALL ON SCHEMA internal FROM mcp_readonly;
