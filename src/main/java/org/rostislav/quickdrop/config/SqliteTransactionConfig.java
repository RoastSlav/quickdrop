package org.rostislav.quickdrop.config;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import org.hibernate.engine.spi.SessionImplementor;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteConnectionConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Starts every write transaction with {@code BEGIN IMMEDIATE}. A deferred transaction that
 * reads before it writes fails with {@code SQLITE_BUSY_SNAPSHOT}, regardless of
 * {@code busy_timeout}, if another connection commits in between. Read-only transactions
 * stay deferred so they never wait for the write lock.
 */
@Configuration
public class SqliteTransactionConfig {

    @Bean
    public JpaTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        JpaTransactionManager manager = new JpaTransactionManager() {
            @Override
            public void afterPropertiesSet() {
                super.afterPropertiesSet();
                // Set afterwards: super replaces the dialect with the entity manager factory's.
                setJpaDialect(new ImmediateWriteDialect());
            }
        };
        manager.setEntityManagerFactory(entityManagerFactory);
        return manager;
    }

    private static final class ImmediateWriteDialect extends HibernateJpaDialect {
        @Override
        public Object beginTransaction(EntityManager entityManager, TransactionDefinition definition)
                throws PersistenceException, SQLException, TransactionException {
            if (definition.isReadOnly()) {
                return super.beginTransaction(entityManager, definition);
            }

            Connection connection = entityManager.unwrap(SessionImplementor.class)
                    .getJdbcCoordinator().getLogicalConnection().getPhysicalConnection();
            SQLiteConnectionConfig config = connection.unwrap(SQLiteConnection.class).getConnectionConfig();
            SQLiteConfig.TransactionMode previous = config.getTransactionMode();
            config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            try {
                return super.beginTransaction(entityManager, definition);
            } catch (RuntimeException | SQLException e) {
                restoreAutoCommit(connection);
                throw e;
            } finally {
                // The driver opens the next transaction inside commit(); that one must not
                // wait for the lock, or commit() could fail after the data was committed.
                config.setTransactionMode(previous);
            }
        }

        /**
         * A failed BEGIN leaves the driver outside auto-commit with no open transaction, so the
         * pooled connection would run its next "transaction" statement by statement.
         */
        private static void restoreAutoCommit(Connection connection) {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException expected) {
                // There is nothing to commit; the driver resets the flag before finding that out.
            }
        }
    }
}
