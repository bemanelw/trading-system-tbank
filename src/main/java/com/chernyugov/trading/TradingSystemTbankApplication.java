package com.chernyugov.trading;

import com.chernyugov.trading.cli.TerminalCommand;
import com.chernyugov.trading.config.LocalSettings;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class, proxyBeanMethods = false)
@EnableScheduling
public class TradingSystemTbankApplication {
    public static void main(String[] args) {
        try {
            if (args.length > 0 && TerminalCommand.supports(args[0])) {
                TerminalCommand.run(args);
                return;
            }
            boolean demo = args.length > 0 && "demo".equals(args[0]);
            boolean watch = args.length > 0 && "watch".equals(args[0]);
            if (args.length > 2 || args.length > 0 && !demo && !watch && !"serve".equals(args[0])) {
                throw new IllegalArgumentException(TerminalCommand.USAGE);
            }
            String port = args.length == 2 ? Integer.toString(Integer.parseInt(args[1])) : "8080";
            String bind = demo || watch ? "127.0.0.1" : LocalSettings.value("TERMINAL_BIND", "127.0.0.1");
            new SpringApplicationBuilder(TradingSystemTbankApplication.class)
                    .run("--server.port=" + port, "--server.address=" + bind, "--terminal.demo=" + (demo || watch),
                            "--terminal.monitor=" + !demo);
        } catch (Exception e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
