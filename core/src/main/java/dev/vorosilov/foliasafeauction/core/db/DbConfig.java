package dev.vorosilov.foliasafeauction.core.db;

/** Connection settings. {@code jdbcUrl} is a full MariaDB JDBC URL, kept separate from credentials. */
public record DbConfig(String jdbcUrl, String user, String password, int poolSize) {

    public DbConfig {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl is required");
        }
        if (poolSize < 1) {
            throw new IllegalArgumentException("poolSize must be >= 1");
        }
    }

    public static DbConfig of(String host, int port, String database, String user, String password, int poolSize) {
        String url = "jdbc:mariadb://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=utf8&connectionCollation=utf8mb4_bin";
        return new DbConfig(url, user, password, poolSize);
    }
}
