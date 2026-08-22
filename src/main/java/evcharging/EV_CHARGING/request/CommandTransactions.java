package evcharging.EV_CHARGING.request;

import java.sql.SQLException;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CommandTransactions {
    private static final int MAX_ATTEMPTS = 3;
    private final TransactionTemplate transaction;

    CommandTransactions(PlatformTransactionManager manager) {
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public <T> T execute(Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Start the command outside an existing transaction");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                // execute returns only after the commit, including deferred constraint checks.
                return transaction.execute(status -> work.get());
            } catch (RuntimeException failure) {
                if (!retryable(failure)) throw failure;
                if (attempt == MAX_ATTEMPTS) throw new ApiError.Failure(ApiError.RETRY_EXHAUSTED);
            }
        }
    }

    private boolean retryable(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return "40001".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState());
            }
        }
        return false;
    }
}
