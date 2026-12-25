package com.game.gateway.store;

import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.SchemaScript;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.support.TransactionOperations;

/**
 * 引入本模块的进程自动得到 {@link GatewayStore}（数据源、MyBatis、事务模板由 Spring Boot starter 装配）。
 * 表只由 game-gateway 的发布步骤 {@code --migrate} 建；这里只读核对，game-gateway 与用它的 game-data 都一样。
 */
@AutoConfiguration
@MapperScan(basePackageClasses = GatewayStoreMapper.class, annotationClass = Mapper.class)
public class GatewayStoreAutoConfiguration {

    /** 区服目录、白名单、公告三张表，归 game-gateway。 */
    public static final SchemaScript TABLES = new SchemaScript("/db/game-gateway-schema.sql");

    @Bean
    @ConditionalOnMissingBean
    @DependsOnDatabaseInitialization
    public GatewayStore gatewayStore(GatewayStoreMapper mapper, TransactionOperations transactionOperations,javax.sql.DataSource source) {
        SchemaMigration.verify("game-gateway", source, List.of(), TABLES);
        return new GatewayStore(mapper, transactionOperations, System::currentTimeMillis);
    }
}
