package evcharging.EV_CHARGING.identity;

import evcharging.EV_CHARGING.request.ApiError;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

interface VerificationMail {
    void deliver(String email, String proof);
}

@Component
@Profile({"local", "test"})
class DevelopmentMailbox implements VerificationMail {
    private final Path directory;

    DevelopmentMailbox(@Value("${evcharge.mail-directory:.dev-mail}") Path directory) {
        this.directory = directory;
    }

    @Override
    public void deliver(String email, String proof) {
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(UUID.randomUUID() + ".txt"),
                    email + "\n" + proof + "\n", StandardOpenOption.CREATE_NEW);
        } catch (IOException failure) {
            throw new ApiError.Failure(ApiError.UNAVAILABLE);
        }
    }
}
