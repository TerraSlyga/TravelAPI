package sumdu.edu.ua.travelapi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import sumdu.edu.ua.travelapi.sharding.cli.ShardSqlMigrationCli;

import java.util.Arrays;

@SpringBootApplication
public class TravelApiApplication {

    public static void main(String[] args) {
        if (args != null && Arrays.asList(args).contains("--migrate-sql")) {
            int exitCode = ShardSqlMigrationCli.run(args, System.out, System.err);
            System.exit(exitCode);
        }
        SpringApplication.run(TravelApiApplication.class, args);
    }

}
