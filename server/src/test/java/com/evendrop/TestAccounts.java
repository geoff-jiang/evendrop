package com.evendrop;

import java.util.UUID;

import com.evendrop.account.Sessions;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Accounts that skip signing up. */
public class TestAccounts {

    private final JdbcClient jdbc;
    private final Sessions sessions;

    TestAccounts(JdbcClient jdbc, Sessions sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    public UUID create() {
        UUID id = UUID.randomUUID();
        add(id);
        return id;
    }

    /** A Cookie header that signs this account in. Creates the account if needed. */
    public String cookie(UUID accountId) {
        add(accountId);
        return Sessions.COOKIE + "=" + sessions.start(accountId);
    }

    private void add(UUID id) {
        jdbc.sql("insert into accounts (id, email, password_hash) values (:id, :email, '!') on conflict do nothing")
                .param("id", id).param("email", id + "@example.com")
                .update();
    }
}
