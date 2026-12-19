package com.zifang.z.wf.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zifang.z.wf.core.definition.WfDefinition;
import com.zifang.z.wf.core.persistence.InMemoryWorkflowPersistence;

class WfDefinitionQueryTest {

    private WfRepositoryService repository;

    @BeforeEach
    void setUp() {
        InMemoryWorkflowPersistence persistence = new InMemoryWorkflowPersistence();
        persistence.initialize();
        repository = new WfRepositoryService(persistence);
    }

    private String bpmn(String key, String name, String category) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                + " xmlns:zifang=\"https://zifang.com/bpmn\" targetNamespace=\"x\">\n"
                + "  <process id=\"" + key + "\" name=\"" + name + "\""
                + " zifang:category=\"" + category + "\" isExecutable=\"true\">\n"
                + "    <startEvent id=\"s1\"/>\n"
                + "    <userTask id=\"approve\" name=\"审批\" zifang:assignee=\"boss\"/>\n"
                + "    <endEvent id=\"e1\"/>\n"
                + "    <sequenceFlow id=\"f1\" sourceRef=\"s1\" targetRef=\"approve\"/>\n"
                + "    <sequenceFlow id=\"f2\" sourceRef=\"approve\" targetRef=\"e1\"/>\n"
                + "  </process>\n"
                + "</definitions>\n";
    }

    private void deploySamples() {
        repository.deployXml(bpmn("leaveProcess", "请假流程", "hr"), "leaveProcess");
        repository.deployXml(bpmn("leaveProcess", "请假流程", "hr"), "leaveProcess");
        repository.deployXml(bpmn("expenseProcess", "报销流程", "fin"), "expenseProcess");
        repository.suspendDefinition("expenseProcess", 1);
    }

    @Test
    @DisplayName("默认每个 key 只返回最新版本")
    void latestOnlyByDefault() {
        deploySamples();
        List<WfDefinition> all = repository.queryDefinitions(new WfDefinitionQuery());
        assertEquals(2, all.size());
        assertEquals("expenseProcess", all.get(0).getKey());
        assertEquals(1, all.get(0).getVersion());
        assertEquals("leaveProcess", all.get(1).getKey());
        assertEquals(2, all.get(1).getVersion());
    }

    @Test
    @DisplayName("版本区间、分类、停用状态与 latestOnly 可组合过滤")
    void combinesVersionCategoryAndSuspended() {
        deploySamples();
        List<WfDefinition> history = repository.queryDefinitions(
                new WfDefinitionQuery().setVersion(1).setLatestOnly(false));
        assertEquals(2, history.size());

        List<WfDefinition> latestWithVersion = repository.queryDefinitions(
                new WfDefinitionQuery().setVersion(1).setLatestOnly(true));
        assertEquals(1, latestWithVersion.size());
        assertEquals("expenseProcess", latestWithVersion.get(0).getKey());

        assertEquals(2, repository.queryDefinitions(new WfDefinitionQuery()
                .setCategory("hr").setSuspended(false).setLatestOnly(false)).size());
        List<WfDefinition> suspended = repository.queryDefinitions(new WfDefinitionQuery()
                .setCategory("fin").setSuspended(true));
        assertEquals(1, suspended.size());
        assertEquals(1, suspended.get(0).getVersion());

        List<WfDefinition> range = repository.queryDefinitions(new WfDefinitionQuery()
                .setVersionFrom(2).setVersionTo(2).setLatestOnly(false));
        assertEquals(1, range.size());
        assertEquals("leaveProcess", range.get(0).getKey());
    }

    @Test
    @DisplayName("精确 key 与名称模糊过滤，倒置版本区间直接报错")
    void exactKeyNameLikeAndInvalidRange() {
        deploySamples();
        List<WfDefinition> versions = repository.queryDefinitions(
                new WfDefinitionQuery().setKey("leaveProcess").setLatestOnly(false));
        assertEquals(2, versions.size());
        assertEquals(2, versions.get(0).getVersion());
        assertEquals(1, versions.get(1).getVersion());

        assertEquals(1, repository.queryDefinitions(new WfDefinitionQuery()
                .setNameLike("请假").setLatestOnly(false)).stream()
                .map(WfDefinition::getKey).distinct().count());
        assertEquals(2, repository.queryDefinitions(new WfDefinitionQuery()
                .setNameLike("请假").setLatestOnly(false)).size());

        assertThrows(WfEngineException.class, () -> repository.queryDefinitions(
                new WfDefinitionQuery().setVersionFrom(3).setVersionTo(1)));
    }
}
