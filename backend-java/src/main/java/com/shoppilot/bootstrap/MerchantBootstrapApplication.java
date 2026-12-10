package com.shoppilot.bootstrap;

import com.shoppilot.backend.config.AuthConfig;
import com.shoppilot.backend.config.MyBatisConfig;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration;
import org.mybatis.spring.boot.autoconfigure.MybatisLanguageDriverAutoConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.io.Console;
import java.io.InputStream;
import java.io.PrintStream;

/**
 * 独立的生产环境一次性商家与管理员账号初始化 CLI 入口。
 * <p>
 * 仅装配最小 Spring 非 Web 上下文（DataSource、TransactionManager、MyBatis、BCryptPasswordEncoder(12)），
 * 绝不启动 Tomcat/HTTP 服务，绝不初始化 Redis、Agent Runtime 或 Execution Recovery，
 * 也不影响正在运行的生产 backend-java 容器。
 */
@Configuration(proxyBeanMethods = false)
@ImportAutoConfiguration({
        DataSourceAutoConfiguration.class,
        JdbcTemplateAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class,
        TransactionAutoConfiguration.class,
        MybatisLanguageDriverAutoConfiguration.class,
        MybatisAutoConfiguration.class
})
@Import({
        AuthConfig.class,
        MyBatisConfig.class
})
public class MerchantBootstrapApplication {
    private static final Logger log = LoggerFactory.getLogger(MerchantBootstrapApplication.class);

    @Bean
    BootstrapLockManager bootstrapLockManager(DataSource dataSource) {
        return new MySqlBootstrapLockManager(dataSource);
    }

    @Bean
    MerchantBootstrapService merchantBootstrapService(MerchantMapper merchantMapper,
                                                      SysUserMapper sysUserMapper,
                                                      PasswordEncoder passwordEncoder,
                                                      PlatformTransactionManager transactionManager,
                                                      BootstrapLockManager lockManager) {
        return new MerchantBootstrapService(
                merchantMapper,
                sysUserMapper,
                passwordEncoder,
                transactionManager,
                lockManager
        );
    }

    public static void main(String[] args) {
        int exitCode = run(args, System.console(), System.in, System.out, System.err);
        System.exit(exitCode);
    }

    static int run(String[] args, Console console, InputStream stdin, PrintStream out, PrintStream err) {
        try {
            BootstrapCliArgs parsed = BootstrapCliArgs.parse(args);
            if (parsed.helpRequested()) {
                out.print(BootstrapCliArgs.usageText());
                return 0;
            }

            // 在建立数据库连接前完成密码读取与严格参数校验，避免无效输入触发数据库连接。
            String rawPassword = BootstrapPasswordReader.readPassword(parsed, console, stdin);
            BootstrapRequest request = new BootstrapRequest(
                    parsed.merchantCode(),
                    parsed.merchantName(),
                    parsed.username(),
                    parsed.displayName(),
                    rawPassword
            );
            request.validateAndNormalizeUsername();

            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(MerchantBootstrapApplication.class)
                    .web(WebApplicationType.NONE)
                    .bannerMode(Banner.Mode.OFF)
                    .logStartupInfo(false)
                    .registerShutdownHook(true)
                    .run()) {
                MerchantBootstrapService service = context.getBean(MerchantBootstrapService.class);
                BootstrapResult result = service.bootstrap(request);
                // 仅在数据库事务已提交且锁已释放后输出成功结果（无密码、无哈希）。
                out.println("初始化成功（事务已提交）：");
                out.println("  merchant_id     = " + result.merchantId());
                out.println("  merchant_code   = " + result.merchantCode());
                out.println("  merchant_name   = " + result.merchantName());
                out.println("  merchant_status = " + result.merchantStatus());
                out.println("  user_id         = " + result.userId());
                out.println("  username        = " + result.username());
                out.println("  display_name    = " + result.displayName());
                out.println("  role            = " + result.role());
                out.println("  user_status     = " + result.userStatus());
                return 0;
            }
        } catch (BootstrapException ex) {
            log.error("初始化失败 [{}]: {}", ex.errorCode(), ex.getMessage());
            err.println("初始化失败 [" + ex.errorCode() + "]: " + ex.getMessage());
            return ex.errorCode().exitCode();
        } catch (RuntimeException ex) {
            log.error("初始化发生未预期异常: {}", ex.getClass().getSimpleName());
            err.println("初始化失败 [INTERNAL_ERROR]: " + ex.getClass().getSimpleName());
            return 1;
        }
    }
}
