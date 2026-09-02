package evcharging.EV_CHARGING.payment.mock;

import java.security.SecureRandom;
import java.util.Base64;

import javax.sql.DataSource;

import evcharging.EV_CHARGING.request.CommandTransactions;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile({"local", "test"})
class MockConfiguration {
    @Bean
    MockCallbacks mockCallbacks(ApplicationEventPublisher events, JsonMapper json,
                                @Value("${evcharge.mock.key:}") String key) {
        byte[] secret = key.isBlank() ? new SecureRandom().generateSeed(32) : Base64.getDecoder().decode(key);
        if (secret.length < 32) throw new IllegalStateException("Mock key requires at least 32 bytes");
        return new MockCallbacks(json, events, secret);
    }

    @Bean
    MockGateway mockGateway(DataSource source, JdbcClient db, CommandTransactions transactions,
                            MockCallbacks callbacks, @Value("${evcharge.mock.mode:CAPTURE}") MockGateway.Mode mode) {
        Flyway.configure().dataSource(source).defaultSchema("ev_mock").schemas("ev_mock")
                .locations("classpath:db/mock").cleanDisabled(true).baselineOnMigrate(false).load().migrate();
        return new MockGateway(db, transactions, callbacks, mode);
    }
}
