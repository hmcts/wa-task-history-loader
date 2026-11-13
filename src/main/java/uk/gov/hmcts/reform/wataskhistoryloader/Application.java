package uk.gov.hmcts.reform.wataskhistoryloader;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Command;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkSchema;

import java.util.List;
import java.util.TimeZone;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@SuppressWarnings("HideUtilityClassConstructor") // Spring needs a constructor, its not a utility class
@Slf4j
public class Application implements ApplicationRunner {

    @Autowired
    private LoaderProperties properties;

    @Autowired
    private WorkSchema workSchema;

    @Autowired
    private List<LoaderStep> steps;

    public static void main(final String[] args) {
        // Every timestamp this tool reads or writes is a UTC timestamp without a zone.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(Application.class, args);
    }

    @Override
    public void run(ApplicationArguments args) {
        Command command = properties.getCommand();
        if (command == Command.NONE) {
            log.info("No command given, nothing to do. Set history-loader.command to one of {}",
                     List.of(Command.values()));
            return;
        }
        LoaderStep step = steps.stream()
            .filter(candidate -> candidate.command() == command)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("No step is registered for command " + command));

        log.info("Running {} in {} mode, work schema {}", command, properties.getMode(), workSchema.name());
        workSchema.create();
        step.run();
        log.info("Finished {}", command);
    }
}
