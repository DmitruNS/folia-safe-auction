package dev.vorosilov.foliasafeauction.core.db;

import java.sql.Connection;
import java.sql.SQLException;

@FunctionalInterface
public interface TxBody<T> {
    Tx<T> run(Connection connection) throws SQLException;
}
