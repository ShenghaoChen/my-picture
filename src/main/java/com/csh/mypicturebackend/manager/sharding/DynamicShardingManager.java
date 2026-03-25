package com.csh.mypicturebackend.manager.sharding;

import com.baomidou.mybatisplus.extension.toolkit.SqlRunner;
import com.csh.mypicturebackend.model.entity.Space;
import com.csh.mypicturebackend.model.enums.SpaceLevelEnum;
import com.csh.mypicturebackend.model.enums.SpaceTypeEnum;
import com.csh.mypicturebackend.service.SpaceService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.shardingsphere.driver.jdbc.core.connection.ShardingSphereConnection;
import org.apache.shardingsphere.infra.metadata.database.rule.RuleMetaData;
import org.apache.shardingsphere.mode.manager.ContextManager;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.sharding.rule.ShardingRule;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@Slf4j
public class DynamicShardingManager {

    @Resource
    private DataSource dataSource;

    @Resource
    private SpaceService spaceService;

    private static final String LOGIC_TABLE_NAME = "picture";
    private static final String DS_NAME = "yu_picture";

    @PostConstruct
    public void initialize() {
        log.info("Initialize dynamic sharding configuration");
        try {
            updateShardingTableNodes();
        } catch (Exception e) {
            // Do not break application startup when schema or metadata is not ready.
            log.warn("Skip dynamic sharding initialization at startup: {}", e.getMessage());
            log.debug("Dynamic sharding initialization stack trace", e);
        }
    }

    private Set<String> fetchAllPictureTableNames() {
        try {
            Set<Long> spaceIds = spaceService.lambdaQuery()
                    .eq(Space::getSpaceType, SpaceTypeEnum.TEAM.getValue())
                    .list()
                    .stream()
                    .map(Space::getId)
                    .collect(Collectors.toSet());
            Set<String> tableNames = spaceIds.stream()
                    .map(spaceId -> LOGIC_TABLE_NAME + "_" + spaceId)
                    .collect(Collectors.toSet());
            tableNames.add(LOGIC_TABLE_NAME);
            return tableNames;
        } catch (Exception e) {
            log.warn("Load team spaces failed, fallback to logic table only: {}", e.getMessage());
            return Set.of(LOGIC_TABLE_NAME);
        }
    }

    private void updateShardingTableNodes() {
        Set<String> tableNames = fetchAllPictureTableNames();
        String newActualDataNodes = tableNames.stream()
                .map(tableName -> DS_NAME + "." + tableName)
                .collect(Collectors.joining(","));
        log.info("Dynamic actual-data-nodes = {}", newActualDataNodes);

        ContextManager contextManager = getContextManager();
        String databaseName = resolveDatabaseName(contextManager);
        RuleMetaData ruleMetaData = contextManager.getMetaDataContexts()
                .getMetaData()
                .getDatabase(databaseName)
                .getRuleMetaData();

        Optional<ShardingRule> shardingRule = ruleMetaData.findSingleRule(ShardingRule.class);
        if (shardingRule.isEmpty()) {
            log.error("Sharding rule not found, skip dynamic table update");
            return;
        }

        ShardingRuleConfiguration ruleConfig = (ShardingRuleConfiguration) shardingRule.get().getConfiguration();
        List<ShardingTableRuleConfiguration> updatedRules = ruleConfig.getTables()
                .stream()
                .map(oldTableRule -> {
                    if (LOGIC_TABLE_NAME.equals(oldTableRule.getLogicTable())) {
                        ShardingTableRuleConfiguration newTableRuleConfig =
                                new ShardingTableRuleConfiguration(LOGIC_TABLE_NAME, newActualDataNodes);
                        newTableRuleConfig.setDatabaseShardingStrategy(oldTableRule.getDatabaseShardingStrategy());
                        newTableRuleConfig.setTableShardingStrategy(oldTableRule.getTableShardingStrategy());
                        newTableRuleConfig.setKeyGenerateStrategy(oldTableRule.getKeyGenerateStrategy());
                        newTableRuleConfig.setAuditStrategy(oldTableRule.getAuditStrategy());
                        return newTableRuleConfig;
                    }
                    return oldTableRule;
                })
                .collect(Collectors.toList());
        ruleConfig.setTables(updatedRules);

        try {
            contextManager.getMetaDataContextManager()
                    .getDatabaseRuleConfigurationManager()
                    .alterRuleConfiguration(databaseName, ruleConfig);
            log.info("Dynamic sharding rule updated, database = {}", databaseName);
        } catch (SQLException e) {
            log.error("Failed to alter sharding rule configuration", e);
        }
    }

    private String resolveDatabaseName(ContextManager contextManager) {
        String preSelected = contextManager.getPreSelectedDatabaseName();
        if (preSelected != null && !preSelected.isEmpty()) {
            return preSelected;
        }
        return contextManager.getMetaDataContexts()
                .getMetaData()
                .getAllDatabases()
                .stream()
                .findFirst()
                .map(database -> database.getName())
                .orElseThrow(() -> new IllegalStateException("No ShardingSphere database found"));
    }

    private ContextManager getContextManager() {
        try (ShardingSphereConnection connection = dataSource.getConnection().unwrap(ShardingSphereConnection.class)) {
            return connection.getContextManager();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get ShardingSphere ContextManager", e);
        }
    }

    public void createSpacePictureTable(Space space) {
        if (space.getSpaceType() == SpaceTypeEnum.TEAM.getValue()
                && space.getSpaceLevel() == SpaceLevelEnum.FLAGSHIP.getValue()) {
            Long spaceId = space.getId();
            String tableName = "picture_" + spaceId;
            String createTableSql = "CREATE TABLE " + tableName + " LIKE picture";
            try {
                SqlRunner.db().update(createTableSql);
                updateShardingTableNodes();
            } catch (Exception e) {
                log.error("Create sharding table failed, spaceId = {}", space.getId(), e);
            }
        }
    }
}
