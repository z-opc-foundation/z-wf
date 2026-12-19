package com.zifang.z.wf.core.service;

import java.io.Serializable;

/**
 * 流程定义查询条件（对应 Camunda {@code ProcessDefinitionQuery}）。
 *
 * <p>与部署历史查询的分工：部署历史面向"这段时间部署过什么"；
 * 这里面向"现在要启动/展示哪些定义版本"，支持 key、名称、分类、版本区间、
 * 停用状态与是否只看最新版本的组合。
 */
public class WfDefinitionQuery implements Serializable {

    private static final long serialVersionUID = 1L;

    private String key;

    private String keyLike;

    private String nameLike;

    private String category;

    private Integer version;

    private Integer versionFrom;

    private Integer versionTo;

    private Boolean suspended;

    /** 是否每个 key 只返回最新版本；默认 true。 */
    private Boolean latestOnly = Boolean.TRUE;

    public String getKey() {
        return key;
    }

    public WfDefinitionQuery setKey(String key) {
        this.key = key;
        return this;
    }

    public String getKeyLike() {
        return keyLike;
    }

    public WfDefinitionQuery setKeyLike(String keyLike) {
        this.keyLike = keyLike;
        return this;
    }

    public String getNameLike() {
        return nameLike;
    }

    public WfDefinitionQuery setNameLike(String nameLike) {
        this.nameLike = nameLike;
        return this;
    }

    public String getCategory() {
        return category;
    }

    public WfDefinitionQuery setCategory(String category) {
        this.category = category;
        return this;
    }

    public Integer getVersion() {
        return version;
    }

    public WfDefinitionQuery setVersion(Integer version) {
        this.version = version;
        return this;
    }

    public Integer getVersionFrom() {
        return versionFrom;
    }

    public WfDefinitionQuery setVersionFrom(Integer versionFrom) {
        this.versionFrom = versionFrom;
        return this;
    }

    public Integer getVersionTo() {
        return versionTo;
    }

    public WfDefinitionQuery setVersionTo(Integer versionTo) {
        this.versionTo = versionTo;
        return this;
    }

    public Boolean getSuspended() {
        return suspended;
    }

    public WfDefinitionQuery setSuspended(Boolean suspended) {
        this.suspended = suspended;
        return this;
    }

    public Boolean getLatestOnly() {
        return latestOnly;
    }

    public WfDefinitionQuery setLatestOnly(Boolean latestOnly) {
        this.latestOnly = latestOnly == null ? Boolean.TRUE : latestOnly;
        return this;
    }

    public WfDefinitionQuery assertConsistent() {
        if (versionFrom != null && versionTo != null && versionTo < versionFrom) {
            throw new WfEngineException("版本号的上界小于下界: from=" + versionFrom
                    + " to=" + versionTo);
        }
        return this;
    }
}
