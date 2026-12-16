package dev.replica.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.flywaydb.core.Flyway;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

/** One schema per legal entity and business unit. Only server configuration selects schemas. */
public final class BookScope extends OncePerRequestFilter {
    public static final String HEADER = "X-Book-Scope";
    public static final String DEFAULT = "BANK/RETAIL";
    private static final ThreadLocal<Access> CURRENT = new ThreadLocal<>();
    private final Map<String, Access> users = new HashMap<>();
    private final Map<String, String> schemas = new HashMap<>();
    private final boolean accounting;

    private record Access(String scope, String actor, String role, String token) {}

    public BookScope(String config, boolean accounting) {
        this.accounting = accounting;
        schemas.put(DEFAULT, "public");
        if (config.isBlank()) return;
        if (config.startsWith(";") || config.endsWith(";"))
            throw new IllegalArgumentException("Empty book user");
        for (String entry : config.split(";")) {
            String[] fields = entry.split(":", -1);
            if (fields.length != 4
                    || !fields[0].matches("[A-Z][A-Z0-9]{0,23}/[A-Z][A-Z0-9]{0,23}")
                    || !fields[1].matches("[A-Za-z0-9_.-]+")
                    || !fields[2].matches("READ|WRITE|CONTROL")
                    || fields[3].length() < 24
                    || fields[3].isBlank())
                throw new IllegalArgumentException("Invalid book access configuration");
            Access user = new Access(fields[0], fields[1], fields[2], fields[3]);
            if (users.putIfAbsent(user.token(), user) != null)
                throw new IllegalArgumentException("Duplicate token");
            schemas.putIfAbsent(
                    user.scope(),
                    "book_" + user.scope().replace('/', '_').toLowerCase(java.util.Locale.ROOT));
        }
    }

    public static String scope() {
        return CURRENT.get() == null ? DEFAULT : CURRENT.get().scope();
    }

    public static String actor() {
        return CURRENT.get() == null ? "local" : CURRENT.get().actor();
    }

    public static String token() {
        return CURRENT.get() == null ? null : CURRENT.get().token();
    }

    public static void control() {
        if (CURRENT.get() != null && !"CONTROL".equals(CURRENT.get().role()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Control role required");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String scope = req.getHeader(HEADER);
        if (scope == null) scope = DEFAULT;
        if (users.isEmpty()) {
            if (!java.net.InetAddress.getByName(req.getRemoteAddr()).isLoopbackAddress()
                    || !DEFAULT.equals(scope)) {
                res.sendError(403);
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        String header = req.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            res.sendError(401);
            return;
        }
        byte[] supplied = header.substring(7).getBytes(StandardCharsets.UTF_8);
        Access access = null;
        for (var entry : users.values()) {
            if (MessageDigest.isEqual(supplied, entry.token().getBytes(StandardCharsets.UTF_8)))
                access = entry;
        }
        if (access == null) {
            res.sendError(401);
            return;
        }
        if (!scope.equals(access.scope())
                || !"GET".equals(req.getMethod())
                        && !access.role().equals("CONTROL")
                        && !(accounting
                                && access.role().equals("WRITE")
                                && req.getMethod().equals("POST")
                                && req.getRequestURI()
                                        .equals(req.getContextPath() + "/bookings"))) {
            res.sendError(403);
            return;
        }
        try {
            CURRENT.set(access);
            chain.doFilter(req, res);
        } finally {
            CURRENT.remove();
        }
    }

    /** For background work only. Always reset the scope on the scheduler thread. */
    public void forEachBook(Runnable work) {
        if (CURRENT.get() != null || !accounting)
            throw new IllegalStateException("Unexpected worker context");
        for (String book : schemas.keySet()) {
            if (!users.isEmpty() && users.values().stream().noneMatch(u -> u.scope().equals(book)))
                continue;
            try {
                CURRENT.set(new Access(book, "scheduler", "CONTROL", null));
                work.run();
            } finally {
                CURRENT.remove();
            }
        }
    }

    public DataSource route(DataSource pool) {
        return new DelegatingDataSource(pool) {
            @Override
            public Connection getConnection() throws SQLException {
                return select(super.getConnection());
            }

            @Override
            public Connection getConnection(String user, String pass) throws SQLException {
                return select(super.getConnection(user, pass));
            }

            private Connection select(Connection c) throws SQLException {
                try {
                    c.setSchema(schemas.get(scope()));
                    return c;
                } catch (SQLException e) {
                    c.close();
                    throw e;
                }
            }
        };
    }

    public void migrate(DataSource pool) {
        schemas.forEach(
                (scope, schema) -> {
                    if (DEFAULT.equals(scope)) return;
                    Flyway.configure()
                            .dataSource(pool)
                            .schemas(schema)
                            .defaultSchema(schema)
                            .locations(accounting ? "classpath:db/accounting" : "classpath:db/gl")
                            .load()
                            .migrate();
                    if (accounting) {
                        String[] parts = scope.split("/");
                        new org.springframework.jdbc.core.JdbcTemplate(pool)
                                .update(
                                        "UPDATE "
                                                + schema
                                                + ".position_container SET entity=?,business_unit=?"
                                                + " WHERE entity<>? OR business_unit<>?",
                                        parts[0],
                                        parts[1],
                                        parts[0],
                                        parts[1]);
                    }
                });
    }
}
