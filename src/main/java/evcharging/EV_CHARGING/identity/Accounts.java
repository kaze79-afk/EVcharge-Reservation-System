package evcharging.EV_CHARGING.identity;

import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import static evcharging.EV_CHARGING.request.ApiError.*;

@Service
class Accounts {
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final PasswordEncoder passwords;
    private final ObjectProvider<VerificationMail> mail;
    private final String dummyHash;

    Accounts(JdbcClient db, TransactionTemplate tx, PasswordEncoder passwords, ObjectProvider<VerificationMail> mail) {
        this.db = db;
        this.tx = tx;
        this.passwords = passwords;
        this.mail = mail;
        this.dummyHash = passwords.encode(Credentials.generate());
    }

    void register(IdentityController.Registration form, String role) {
        VerificationMail mailbox = mailbox();
        String hash = passwords.encode(form.password());
        String proof = Credentials.generate();
        record Registered(long id, String email) {}
        String recipient = tx.execute(status -> {
            var registered = db.sql("""
                    insert into ev_mvp.app_user(email, password_hash, display_name, phone)
                    values(lower(btrim(?)), ?, ?, ?) on conflict do nothing returning id, email
                    """).params(form.email(), hash, form.displayName().strip(), form.phone())
                    .query((row, index) -> new Registered(row.getLong(1), row.getString(2)))
                    .optional().orElseThrow(() -> new Failure(EMAIL_TAKEN));
            long id = registered.id();
            db.sql("insert into ev_mvp.user_role(user_id, role) values(?, ?)").params(id, role).update();
            saveProof(id, proof);
            return registered.email();
        });
        mailbox.deliver(recipient, proof);
    }

    private VerificationMail mailbox() {
        VerificationMail adapter = mail.getIfAvailable();
        if (adapter == null) throw new Failure(UNAVAILABLE);
        return adapter;
    }

    private void saveProof(long id, String proof) {
        db.sql("""
                insert into ev_mvp.email_verification(user_id, token_hash, expires_at)
                values (?, ?, clock_timestamp() + interval '30 minutes')
                """).params(id, Credentials.digest(proof)).update();
    }

    void resend(IdentityController.Login form) {
        var mailbox = mailbox();
        long id = authenticate(form);
        String proof = Credentials.generate();
        String recipient = tx.execute(status -> {
            String email = db.sql("""
                    select email from ev_mvp.app_user where id=? and verified_at is null
                    and disabled_at is null for update
                    """).param(id).query(String.class).optional().orElseThrow(() -> new Failure(INVALID_PROOF));
            db.sql("update ev_mvp.email_verification set used_at=clock_timestamp() where user_id=? and used_at is null")
                    .param(id).update();
            saveProof(id, proof);
            return email;
        });
        mailbox.deliver(recipient, proof);
    }

    void verify(String proof) {
        String hash = Credentials.digest(proof);
        tx.executeWithoutResult(status -> {
            long id = db.sql("""
                    select u.id from ev_mvp.app_user u join ev_mvp.email_verification v on v.user_id=u.id
                    where v.token_hash=? and u.verified_at is null and u.disabled_at is null for update of u
                    """).param(hash).query(Long.class).optional().orElseThrow(() -> new Failure(INVALID_PROOF));
            int changed = db.sql("""
                    update ev_mvp.email_verification set used_at=clock_timestamp()
                    where token_hash=? and user_id=? and used_at is null and expires_at>clock_timestamp()
                    """).params(hash, id).update();
            if (changed != 1) throw new Failure(INVALID_PROOF);
            db.sql("update ev_mvp.app_user set verified_at=clock_timestamp() where id=?").param(id).update();
        });
    }

    long authenticate(IdentityController.Login form) {
        record Account(long id, String hash) {}
        Optional<Account> account = db.sql("""
                select id, password_hash from ev_mvp.app_user where lower(btrim(email))=lower(btrim(?))
                """).param(form.email()).query((row, index) -> new Account(row.getLong(1), row.getString(2))).optional();
        if (!passwords.matches(form.password(), account.map(Account::hash).orElse(dummyHash)) || account.isEmpty()) {
            throw new Failure(UNAUTHENTICATED);
        }
        return account.get().id();
    }
}
