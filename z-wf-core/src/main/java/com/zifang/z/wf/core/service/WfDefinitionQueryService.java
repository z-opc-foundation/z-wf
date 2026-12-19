package com.zifang.z.wf.core.service;

import com.zifang.util.core.lang.StringUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.zifang.z.wf.core.definition.WfDefinition;
import com.zifang.z.wf.core.persistence.WfPersistence;

/**
 * 定义查询条件的唯一实现：内存与 JDBC 都只提供"全部版本"，
 * 过滤与"每 key 只取最新"在这里统一完成，避免两边语义漂移。
 */
public class WfDefinitionQueryService {

    private final WfPersistence persistence;

    public WfDefinitionQueryService(WfPersistence persistence) {
        this.persistence = persistence;
    }

    public List<WfDefinition> query(WfDefinitionQuery query) {
        WfDefinitionQuery condition = query == null ? new WfDefinitionQuery() : query;
        condition.assertConsistent();
        List<WfDefinition> all = persistence.findAllDefinitionVersions();
        Map<String, Integer> latestVersionByKey = new HashMap<String, Integer>();
        for (WfDefinition definition : all) {
            String key = definition.getKey();
            Integer current = latestVersionByKey.get(key);
            if (current == null || definition.getVersion() > current) {
                latestVersionByKey.put(key, definition.getVersion());
            }
        }
        List<WfDefinition> result = new ArrayList<WfDefinition>();
        for (WfDefinition definition : all) {
            if (!matches(definition, condition)) {
                continue;
            }
            if (Boolean.TRUE.equals(condition.getLatestOnly())) {
                Integer latest = latestVersionByKey.get(definition.getKey());
                if (latest == null || latest != definition.getVersion()) {
                    continue;
                }
            }
            result.add(definition);
        }
        return result;
    }

    private boolean matches(WfDefinition definition, WfDefinitionQuery query) {
        if (notBlank(query.getKey()) && !query.getKey().equals(definition.getKey())) {
            return false;
        }
        if (notBlank(query.getKeyLike())
                && (definition.getKey() == null
                        || !definition.getKey().contains(query.getKeyLike().trim()))) {
            return false;
        }
        if (notBlank(query.getNameLike())
                && (definition.getName() == null
                        || !definition.getName().contains(query.getNameLike().trim()))) {
            return false;
        }
        if (notBlank(query.getCategory())
                && !query.getCategory().trim().equals(definition.getCategory())) {
            return false;
        }
        if (query.getVersion() != null && definition.getVersion() != query.getVersion()) {
            return false;
        }
        if (query.getVersionFrom() != null && definition.getVersion() < query.getVersionFrom()) {
            return false;
        }
        if (query.getVersionTo() != null && definition.getVersion() > query.getVersionTo()) {
            return false;
        }
        if (query.getSuspended() != null
                && definition.isSuspended() != query.getSuspended().booleanValue()) {
            return false;
        }
        return true;
    }

    private boolean notBlank(String value) {
        return StringUtil.isNotBlank(value);
    }
}
