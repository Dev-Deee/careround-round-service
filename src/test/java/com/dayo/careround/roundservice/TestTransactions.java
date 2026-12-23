package com.dayo.careround.roundservice;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.mockito.Mockito.mock;

/** Runs the callback directly: unit tests have no database. */
public final class TestTransactions {

    private TestTransactions() {}

    public static TransactionTemplate direct() {
        return new TransactionTemplate(mock(PlatformTransactionManager.class));
    }
}
