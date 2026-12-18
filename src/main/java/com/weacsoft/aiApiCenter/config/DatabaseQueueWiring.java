package com.weacsoft.aiApiCenter.config;

import com.weacsoft.jaravel.vendor.event.QueueDispatcher;
import com.weacsoft.jaravel.vendor.queue.database.DatabaseQueueDispatcher;
import com.weacsoft.jaravel.vendor.queue.database.DatabaseQueueDriver;
import com.weacsoft.jaravel.vendor.queue.database.DatabaseQueueWorker;
import com.weacsoft.jaravel.vendor.queue.database.QueueDatabaseProperties;
import com.weacsoft.jaravel.vendor.springboot.core.ContextBeanProvider;
import com.weacsoft.jaravel.vendor.springboot.queuedatabase.OnDatabaseQueueDriverCondition;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Conditional;

/**
 * 消除 database 队列驱动装配中的按类型注入歧义，并修正工作线程的启动时机。
 * <p>
 * vendor 的 {@code QueueDatabaseAutoConfiguration} 在 {@code driver=database} 时
 * 会同时注册两个 {@code QueueDriver} 类型的 Bean：真正的驱动
 * {@code databaseQueueDriver}，以及实现 {@code QueueDriver} 接口的门面
 * {@code QueueDriverHolder}。其自带的 {@code databaseQueueDispatcher} 与
 * {@code databaseQueueWorker} 以 {@code QueueDriver} 为形参做按类型注入，
 * 遇到两个候选且无 {@code @Primary}/{@code @Qualifier} 时抛出
 * {@code NoUniqueBeanDefinitionException}，导致 database 模式无法启动
 * （{@code sync} 模式下只有门面一个候选，故不受影响）。
 * <p>
 * 本配置仅在 {@code jaravel.queue.driver=database} 时生效，用具体类型
 * {@link DatabaseQueueDriver} 重新声明分发器与工作线程，使按类型注入无歧义；
 * 由于 vendor 的对应 Bean 带有 {@code @ConditionalOnMissingBean}（按返回类型匹配），
 * 这里的同名声明会抑制它们，而不改变其余装配。
 */
@Configuration
@Conditional(OnDatabaseQueueDriverCondition.class)
public class DatabaseQueueWiring {

    @Bean
    public QueueDispatcher databaseQueueDispatcher(DatabaseQueueDriver driver,
                                                    ApplicationContext applicationContext) {
        return new DatabaseQueueDispatcher(driver, new ContextBeanProvider(applicationContext));
    }

    /**
     * 工作线程 Bean：只创建、不在此处 start。
     * <p>
     * 返回类型必须是 {@link DatabaseQueueWorker} 本体，vendor 侧
     * {@code @ConditionalOnMissingBean(DatabaseQueueWorker.class)} 才能命中并抑制其
     * 自带的同名 Bean；若返回包装类型，抑制失效，两个同名定义冲突抛
     * {@code BeanDefinitionOverrideException}。
     * <p>
     * 启动推迟到 {@link QueueWorkerLifecycle}（SmartLifecycle）：本项目
     * application.yml 设 {@code jaravel.queue.database.auto-start: false}，vendor 侧
     * 不会自行 start；若在这里直接 {@code worker.start()}，首个工作循环会早于 vendor
     * 的 {@code @RegisterConnection}（ConnectionRegistrar，上下文 refresh 阶段）执行，
     * 撞上「尚未注册任何数据库连接」的 SQLException。故交由容器在 refresh 完成后启动。
     */
    @Bean
    public DatabaseQueueWorker databaseQueueWorker(DatabaseQueueDriver driver,
                                                    QueueDatabaseProperties properties,
                                                    ApplicationContext applicationContext) {
        return new DatabaseQueueWorker(
                driver,
                new ContextBeanProvider(applicationContext),
                properties.getQueues(),
                properties.getMaxAttempts(),
                properties.getRetryDelayMs(),
                properties.getPollIntervalMs(),
                properties.getWorkerThreads()
        );
    }

    /**
     * 把工作线程的启停挂到容器生命周期：refresh 完成（所有连接已注册）后才 start，
     * 容器关闭时优雅 stop。phase 取高位，确保晚于数据源/连接注册组件启动。
     */
    @Bean
    public QueueWorkerLifecycle databaseQueueWorkerLifecycle(DatabaseQueueWorker databaseQueueWorker) {
        return new QueueWorkerLifecycle(databaseQueueWorker);
    }

    static final class QueueWorkerLifecycle implements SmartLifecycle {

        private final DatabaseQueueWorker worker;
        private volatile boolean running = false;

        QueueWorkerLifecycle(DatabaseQueueWorker worker) {
            this.worker = worker;
        }

        @Override
        public void start() {
            worker.start();
            running = true;
        }

        @Override
        public void stop() {
            worker.stop();
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public boolean isAutoStartup() {
            return true;
        }

        @Override
        public int getPhase() {
            return Integer.MAX_VALUE - 100;
        }
    }
}