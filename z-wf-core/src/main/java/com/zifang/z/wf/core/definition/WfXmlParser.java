package com.zifang.z.wf.core.definition;

import com.zifang.util.core.lang.StringUtil;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * BPMN 2.0 XML → {@link WfDefinition} 解析器。
 *
 * <p><b>与 z-util-wf-kernel 的协议一致性</b>：本解析器支持的元素集合与
 * {@code BpmnXmlParser#parseProcessElements} 完全对齐（同一份 BPMN XML 在两条引擎路径上
 * 落到同样的节点/连线），差异只在"多读一层扩展属性"——z-wf 额外读取
 * {@code zifang:*} 命名空间下的审批扩展（assignee / candidateGroups / formKey /
 * delegateClass / script / messageName / defaultFlow 等），这些属性在内置 BPMN 里没有对应位置，
 * 但不能改标准元素名（否则标准 BPMN 工具链认不出来）。
 *
 * <p>扩展属性示例：
 * <pre>{@code
 * <bpmn:userTask id="task1" name="经理审批"
 *               zifang:assignee="manager"
 *               zifang:candidateGroups="dept-managers"
 *               zifang:formKey="leaveForm"
 *               zifang:dueDate="PT24H"/>
 * }</pre>
 *
 * <p>也接受无命名空间前缀的写法（{@code zifang_assignee}），方便手写 XML 与 LogicFlow 导出。
 *
 * <p>XML 安全：禁用 DOCTYPE 与外部实体，防 XXE。
 *
 * @author zifang
 */
public class WfXmlParser {

    /**
     * {@code timerEventDefinition} 里同时出现了多个子元素时记在这里。
     *
     * <p>解析层不替作者挑一个，交给 {@link WfDefinitionValidator} 在部署期报 ERROR。
     */
    public static final String PROPERTY_TIMER_CONFLICT = "zifang:timerConflict";

    /**
     * {@code exclusive} 属性<b>被显式写过</b>的标记（值为 {@code Boolean.TRUE}）。
     *
     * <p>为什么需要它：{@code exclusive} 的<b>默认值是 {@code true}</b>
     * （与 Camunda 一致），所以解析完的字段里「没写」与「写了 true」完全一样，
     * 分不出来。而校验器要报的正是「作者写了、但写在一个用不上它的节点上」——
     * 那必须能区分"没写"和"写了"。
     *
     * <p>于是这里只记「写过」这一个比特，值本身仍以字段为准。
     */
    public static final String PROPERTY_EXCLUSIVE_WRITTEN = "zifang:exclusiveWritten";

    /** messageEventDefinition 与 signalEventDefinition 同时出现。 */
    public static final String PROPERTY_EVENT_CONFLICT = "zifang:eventConflict";


    /** 写了 messageEventDefinition / signalEventDefinition 却没给 name/ref。 */
    public static final String PROPERTY_EVENT_MISSING_REF = "zifang:eventMissingRef";

    /**
     * {@code conditionalEventDefinition} 里的条件表达式。
     *
     * <p>存成 <b>文本</b>而不是编译后的表达式：条件在<b>事件到达那一刻</b>求值，
     * 而那一刻的流程变量与建订阅时不同（审批金额、当前审批人往往在等待期间才定下来）。
     * 存成文本也才留得下"作者到底写了什么"，部署期报语法错时报得出原文。
     */
    public static final String PROPERTY_EVENT_CONDITION = "zifang:eventCondition";

    /** 写了 {@code conditionalEventDefinition} 却没给 {@code <condition>}（或给了空白）。 */
    public static final String PROPERTY_EVENT_CONDITION_EMPTY = "zifang:eventConditionEmpty";

    /** BPMN 2.0 模型命名空间。 */
    private static final String BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL";

    /** 扩展属性前缀（BPMN 文件里声明的 zifang 命名空间）。 */
    public static final String EXT_NS = "http://zifang.com/wf/bpmn/ext";

    /** Camunda 扩展属性命名空间。迁移别人的模型时靠它识别 asyncBefore / caseExpression。 */
    public static final String CAMUNDA_NS = "http://camunda.org/schema/1.0/bpmn";

    /** 扩展属性前缀（无命名空间时的下划线写法）。 */
    public static final String EXT_PREFIX = "zifang_";

    /**
     * 可执行节点元素名 → 归一后的元素名。
     *
     * <p>刻意包含 z-util-wf-kernel 也认识、但本引擎<b>没有独立语义</b>的元素
     * （{@code eventBasedGateway} / {@code transaction} / {@code adHocSubProcess} /
     * {@code intermediate*Event}）。它们在这里被归一到通用任务，
     * 以便"这份 BPMN 我至少读得进来"这件事成立。
     *
     * <p><b>但归一不等于放行。</b> 退化出来的节点会被 {@link #parseNode} 打上
     * {@link WfNode#PROPERTY_UNSUPPORTED_BPMN_ELEMENT} 标记，
     * 由 {@code WfDefinitionValidator} 报 <b>ERROR</b> 挡住部署。
     * 之所以必须挡：{@code eventBasedGateway} 退化成人工任务不是"精度下降"，
     * 是"自动竞速分支"换成了"等人来点"，作者与运行行为之间不再有任何提示。
     * 解析期宽松、部署期严格，是这里唯一不产生静默错误的组合。
     */
    private static final String[][] NODE_ELEMENTS = {
            {"startEvent", "startEvent"},
            {"endEvent", "endEvent"},
            // 终止结束事件（第 36 轮）。此前**不在表里** ⇒ 走未知元素路径 ⇒
            // 被校验器当「不支持的元素」挡住 ⇒ 一份含它的 Camunda 导出模型部署不了，
            // 而它是 Camunda 7 明确支持、且没有任何可替代写法的元素
            // （"并行分支里一方成了、另一方就别做了"只能这么画）。
            // 它进的是**真实类型表**而不是"归一到任务再报错"：
            // 这一类元素有独立语义，退化会让人以为精度下降，
            // 实际是"自动终止"换成了"等人来点"。
            {"terminateEndEvent", "terminateEndEvent"},
            {"userTask", "userTask"},
            {"serviceTask", "serviceTask"},
            {"scriptTask", "scriptTask"},
            {"manualTask", "manualTask"},
            {"sendTask", "sendTask"},
            {"receiveTask", "receiveTask"},
            {"task", "task"},
            {"exclusiveGateway", "exclusiveGateway"},
            {"parallelGateway", "parallelGateway"},
            {"inclusiveGateway", "inclusiveGateway"},
            {"complexGateway", "complexGateway"},
            {"eventBasedGateway", "eventBasedGateway"},
            // 事件网关的出线只能是中间捕获事件。intermediateThrowEvent 收进来是为了
            // 让校验器报出"抛事件未实现"而不是让它退化成任务 —— 抛事件的语义是
            // "主动打断别人"，退化成"等人来点"是另一个流程
            {"intermediateCatchEvent", "intermediateCatchEvent"},
            {"intermediateThrowEvent", "intermediateThrowEvent"},
            // 链接事件：配对键是 @name，语义是"把 token 从图上一处搬到另一处"。
            // 此前它们不在表里，会走未知元素路径 —— 而未知元素不是报错，是
            // parseNode 里按 TASK 收进来并在部署期报「不支持」。
            {"linkThrowEvent", "linkThrowEvent"},
            {"linkCatchEvent", "linkCatchEvent"},
            {"subProcess", "subProcess"},
            // 业务规则任务：求值一张 DMN 决策表（第 24 轮）。
            // 此前不在表里 ⇒ 走未知元素路径 ⇒ 被校验器当"不支持的元素"挡住，
            // 于是"用业务规则任务的流程在本引擎部署不了"，
            // 而决策表本身第 23 轮就补上了，接头却一直空着。
            {"businessRuleTask", "businessRuleTask"},
            {"transaction", "transaction"},
            {"adHocSubProcess", "adHocSubProcess"},
            {"callActivity", "callActivity"},
            {"boundaryEvent", "boundaryEvent"},
            {"cancelEndEvent", "cancelEndEvent"},
    };

    /**
     * 解析 XML 字符串。
     *
     * @throws WfDefinitionException XML 非法或缺少 {@code <process>} 元素
     */
    public WfDefinition parse(String xml) {
        if (xml == null || xml.trim().isEmpty()) {
            throw new WfDefinitionException("BPMN XML 内容为空");
        }
        return parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), null);
    }

    /**
     * 从字节流解析。
     */
    public WfDefinition parse(byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            throw new WfDefinitionException("BPMN XML 内容为空");
        }
        return parse(new ByteArrayInputStream(xmlBytes), null);
    }

    /**
     * 从输入流解析。
     *
     * @param fallbackKey 流程定义 key 缺省时使用（XML 里 {@code <process id>} 为空时）
     */
    public WfDefinition parse(InputStream in, String fallbackKey) {
        Document document = readDocument(in);
        return parseDocument(document, fallbackKey);
    }

    private Document readDocument(InputStream in) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setExpandEntityReferences(false);
            // XXE 防护
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(in);
        } catch (WfDefinitionException e) {
            throw e;
        } catch (Exception e) {
            throw new WfDefinitionException("BPMN XML 解析失败: " + e.getMessage(), e);
        }
    }

    private WfDefinition parseDocument(Document document, String fallbackKey) {
        Element definitions = document.getDocumentElement();
        if (definitions == null) {
            throw new WfDefinitionException("BPMN XML 没有根元素");
        }

        List<Element> processes = elements(definitions, "process");
        if (processes.isEmpty()) {
            throw new WfDefinitionException("BPMN XML 中没有 <process> 元素");
        }

        // 多 <process> 时取第一个，并在描述里标注（同 z-util-wf 的行为）
        Element process = processes.get(0);

        WfDefinition definition = new WfDefinition();
        String key = attr(process, "id");
        if (key == null || key.trim().isEmpty()) {
            key = fallbackKey != null ? fallbackKey : attr(definitions, "id");
        }
        definition.setKey(key);
        definition.setName(StringUtil.firstNonBlank(attr(process, "name"), attr(definitions, "name"), key));
        definition.setCategory(extension(process, "category"));

        List<WfNode> nodes = new ArrayList<>();
        List<WfFlow> flows = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        // ---- 节点 ----
        for (String[] entry : NODE_ELEMENTS) {
            for (Element element : elements(process, entry[0])) {
                // 只取 process 的直接子节点：跳过嵌在 subProcess / boundaryEvent 内部的
                if (!isDirectChildOf(process, element)) {
                    continue;
                }
                WfNode node = parseNode(element, entry[1]);
                if (node == null || node.getId() == null) {
                    continue;
                }
                // 记下"嵌在谁里面"：解析结果是扁平表，父子关系在这里之后就找不回来了，
                // 而校验器要靠它判断哪些内联节点永远不会被执行。
                Element parent = parentElement(element);
                if (parent != null && parent != process) {
                    node.getProperties().put(WfNode.PROPERTY_NESTED_IN, parentId(parent));
                }
                if (!seenIds.add(node.getId())) {
                    throw new WfDefinitionException("BPMN XML 中节点 id 重复: " + node.getId());
                }
                nodes.add(node);
            }
        }

        // ---- 连线 ----
        for (Element element : elements(process, "sequenceFlow")) {
            if (!isDirectChildOf(process, element)) {
                continue;
            }
            WfFlow flow = parseFlow(element);
            if (flow != null) {
                flows.add(flow);
            }
        }

        // ---- 关联线（第 37 轮）----
        // 与 sequenceFlow 分开收：它不承载 token，混进 flows 会让「沿边走」和
        // 「只在补偿时走」两种语义共用一个列表，遍历出线的代码漏判一次就会把
        // 补偿处理器当成普通后继节点执行。
        List<WfAssociation> associations = new ArrayList<>();
        for (Element element : elements(process, "association")) {
            if (!isDirectChildOf(process, element)) {
                continue;
            }
            String sourceRef = attr(element, "sourceRef");
            String targetRef = attr(element, "targetRef");
            if (sourceRef == null || targetRef == null) {
                // 端点缺失报解析期错误而不是丢进校验器：association 不是流程图上的边，
                // 丢了不会有任何「孤立节点」之类的兜底消息，作者只会看到补偿安静地不发生。
                throw new WfDefinitionException("BPMN XML 中 association "
                        + (attr(element, "id") == null ? "(无 id)" : attr(element, "id"))
                        + " 缺少 " + (sourceRef == null ? "sourceRef" : "targetRef")
                        + "：关联线的两端必须写全，否则无法判断它关联了谁");
            }
            associations.add(new WfAssociation(attr(element, "id"), sourceRef, targetRef));
        }

        definition.setNodes(nodes);
        definition.setFlows(flows);
        definition.setAssociations(associations);
        parseDataElements(process, definition);
        definition.buildIndex();
        return definition;
    }

    // ==================== 数据声明（第 46 轮） ====================

    /** BPMN 里会出现的、承载数据声明的四类元素名。 */
    private static final String TAG_DATA_OBJECT = "dataObject";

    private static final String TAG_DATA_STORE = "dataStore";

    private static final String TAG_DATA_OBJECT_REFERENCE = "dataObjectReference";

    private static final String TAG_IO_SPECIFICATION = "ioSpecification";

    /**
     * 解析数据声明：{@code <dataObject>} / {@code <dataStore>} /
     * {@code <dataObjectReference>} / {@code <ioSpecification>} 里的 data 引用 /
     * {@code <dataInputAssociation>} 与 {@code <dataOutputAssociation>}。
     *
     * <p><b>本引擎不执行数据关联、不对 dataStore 做存取</b>（见 {@link WfDataObject} /
     * {@link WfDataStore} 的类注释，与 Camunda 7 的取舍一致）。
     * 这里的全部价值是：<b>把改动前的「静默丢弃」变成「读得进来 + 引用断了部署期报错」</b>。
     *
     * <p><b>用 elements() 的全后代匹配而不是只取 process 的直接子元素</b>：
     * 声明可以写在 {@code <subProcess>} 内部（那是 {@link WfDataScope#STAGE}），
     * 活动级的 {@code ioSpecification} 与数据关联也一律嵌在节点内部而不是 process 上。
     * 「谁声明的」靠 {@link #parentElement} 回溯确定，
     * 一次遍历就能把散在不同深度的声明收齐。
     *
     * <p><b>id 冲突在这里直接抛</b>，与「节点 id 重复」的处置一致：
     * 冲突之后 {@link WfDefinition#dataDeclaration(String)} 只能任选一个返回，
     * 而"端点解析到哪一个"没有理由可讲 —— 那正是本轮要消灭的静默。
     * 端点<b>引用</b>是否解析得到则交给校验器：那是建模问题，
     * 该在「一次报完」的问题清单里出现，而不是在解析期就崩掉整份部署。
     */
    private void parseDataElements(Element process, WfDefinition definition) {
        List<WfDataObject> dataObjects = new ArrayList<>();
        List<WfDataObjectReference> references = new ArrayList<>();
        List<WfDataStore> dataStores = new ArrayList<>();
        List<WfDataAssociation> dataAssociations = new ArrayList<>();
        Set<String> seenDataIds = new HashSet<>();

        for (Element element : elements(process, TAG_DATA_OBJECT)) {
            Element parent = parentElement(element);
            WfDataObject dataObject = new WfDataObject(
                    attr(element, "id"),
                    attr(element, "name"),
                    attr(element, "itemSubjectRef"),
                    // 作用域由声明位置决定：BPMN 里它没有 scope 属性（第 46 轮 WfDataScope）
                    parent == process ? WfDataScope.PROCESS : WfDataScope.STAGE);
            claimDataId(seenDataIds, dataObject.getId(), TAG_DATA_OBJECT);
            dataObjects.add(dataObject);
        }

        for (Element element : elements(process, TAG_DATA_STORE)) {
            WfDataStore store = new WfDataStore();
            store.setId(attr(element, "id"));
            store.setName(attr(element, "name"));
            store.setUnlimited(Boolean.parseBoolean(attr(element, "isUnlimited")));
            store.setCapacity(parseCapacity(element));
            claimDataId(seenDataIds, store.getId(), TAG_DATA_STORE);
            dataStores.add(store);
        }

        for (Element element : elements(process, TAG_DATA_OBJECT_REFERENCE)) {
            WfDataObjectReference reference = new WfDataObjectReference(
                    attr(element, "id"),
                    attr(element, "name"),
                    attr(element, "dataObjectRef"),
                    WfDataObjectReference.Kind.REFERENCE);
            reference.setItemSubjectRef(attr(element, "itemSubjectRef"));
            claimDataId(seenDataIds, reference.getId(), TAG_DATA_OBJECT_REFERENCE);
            references.add(reference);
        }

        // ioSpecification 里的 dataInput / dataOutput：XSD 上它们就是 dataObjectReference
        // 的特化，所以落进同一个列表，只用 kind 区分出处（见 WfDataObjectReference 类注释）
        for (Element ioSpec : elements(process, TAG_IO_SPECIFICATION)) {
            for (Element element : elements(ioSpec, "dataInput")) {
                references.add(dataIoReference(element, "dataInput",
                        WfDataObjectReference.Kind.INPUT, seenDataIds));
            }
            for (Element element : elements(ioSpec, "dataOutput")) {
                references.add(dataIoReference(element, "dataOutput",
                        WfDataObjectReference.Kind.OUTPUT, seenDataIds));
            }
        }

        for (Element element : elements(process, "dataInputAssociation")) {
            dataAssociations.add(parseDataAssociation(element, WfDataDirection.INPUT));
        }
        for (Element element : elements(process, "dataOutputAssociation")) {
            dataAssociations.add(parseDataAssociation(element, WfDataDirection.OUTPUT));
        }

        definition.setDataObjects(dataObjects);
        definition.setDataObjectReferences(references);
        definition.setDataStores(dataStores);
        definition.setDataAssociations(dataAssociations);
    }

    private WfDataObjectReference dataIoReference(Element element, String tag,
                                                   WfDataObjectReference.Kind kind,
                                                   Set<String> seenDataIds) {
        WfDataObjectReference reference = new WfDataObjectReference(
                attr(element, "id"),
                attr(element, "name"),
                attr(element, "dataObjectRef"),
                kind);
        reference.setItemSubjectRef(attr(element, "itemSubjectRef"));
        claimDataId(seenDataIds, reference.getId(), tag);
        return reference;
    }

    private WfDataAssociation parseDataAssociation(Element element, WfDataDirection direction) {
        WfDataAssociation association = new WfDataAssociation();
        association.setId(attr(element, "id"));
        association.setDirection(direction);
        // ownerId 为 null 表示流程级（BPMN 允许把数据关联写在 <process> 下），
        // 判定靠"直接父元素是不是 <process>"，不靠"有没有 id" ——
        // 容器元素允许不写 id，那样判出来会是一个指向空气的 ownerId
        Element owner = parentElement(element);
        if (owner != null && !"process".equals(owner.getLocalName())) {
            association.setOwnerId(attr(owner, "id"));
        }
        association.setSourceRef(attr(element, "sourceRef"));
        association.setTargetRef(attr(element, "targetRef"));
        association.setTransformation(childText(element, "transformation"));
        List<String> assignments = new ArrayList<>();
        for (Element assignment : elements(element, "assignment")) {
            // 存原文不求值（BPMN formal expression 与本仓表达式语法不同，见类注释）
            String text = assignment.getTextContent();
            if (text != null && !text.trim().isEmpty()) {
                assignments.add(text.trim());
            }
        }
        association.setAssignments(assignments);
        return association;
    }

    /**
     * 声明 id 入表并挡重复。
     *
     * <p>与「节点 id 重复」同样在解析期抛：id 冲突时端点解析只能任选一个，
     * 而选哪一个没有理由 —— 那正是本轮要消灭的静默。
     */
    private void claimDataId(Set<String> seenDataIds, String id, String tag) {
        if (id == null) {
            // 缺 id 的由校验器报「缺少 id」：报错时能一次列出所有缺 id 的声明，
            // 而在这里抛会让作者改一个提交一次
            return;
        }
        if (!seenDataIds.add(id)) {
            throw new WfDefinitionException("BPMN XML 中数据声明 id 重复: " + id
                    + "（<" + tag + ">）。dataObject / dataObjectReference / dataStore / ioSpecification"
                    + "里的 dataInput-dataOutput 共用一个 id 空间（BPMN 要求 id 文档级唯一）");
        }
    }

    /**
     * 读 {@code dataStore@capacity}。
     *
     * <p><b>非整数直接抛，而不像 priority 那样"保留默认值继续"</b>：
     * 那条宽容是给 {@code priority} 开的，因为它有真实业务默认值（50）且真的会被执行。
     * {@code capacity} 在本仓<b>只被读一次、从不用于任何判断</b>，
     * 静默丢成一个 {@code null} 只会在走查时让人以为"没配容量"，
     * 而作者明明配了一个写错的值。纯声明元素上，写错就该当场说。
     */
    private Integer parseCapacity(Element element) {
        String raw = attr(element, "capacity");
        if (raw == null) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new WfDefinitionException("BPMN XML 中 dataStore "
                    + (attr(element, "id") == null ? "(无 id)" : attr(element, "id"))
                    + " 的 capacity 不是整数: " + raw);
        }
    }

    /**
     * 解析单个节点元素。
     *
     * @param elementTag 该元素在 BPMN 里的名字（用于识别"退化出来的"节点）
     */
    private WfNode parseNode(Element element, String elementTag) {
        WfNode node = new WfNode();
        node.setId(attr(element, "id"));
        node.setName(StringUtil.firstNonBlank(attr(element, "name"), node.getId()));
        String overrideName = attr(element, "zifang:type");
        WfNodeType resolved = resolveType(elementTag, overrideName);
        node.setType(resolved);
        // 只有"靠退化才变成 TASK"才需要标记：作者显式写了 zifang:type 覆盖时，
        // 是他自己拍板的，引擎不该再拦一次。
        if (resolved == WfNodeType.TASK && !WfNodeType.isNative(elementTag)
                && (overrideName == null || overrideName.trim().isEmpty())) {
            node.getProperties().put(WfNode.PROPERTY_UNSUPPORTED_BPMN_ELEMENT, elementTag);
        }

        // ---- 审批扩展（标准 BPMN 没有的位置）----
        node.setCategory(extension(element, "category"));
        node.setFormKey(extension(element, "formKey"));
        node.setAssignee(extension(element, "assignee"));
        node.setMessageName(extension(element, "messageName"));
        node.setDelegateClass(extension(element, "delegateClass"));
        node.setDelegateExpression(extension(element, "delegateExpression"));
        node.setScript(extension(element, "script"));
        // 被调流程：标准 BPMN 用**子元素** <calledElement>text</calledElement>，
        // z-wf 额外认 zifang:calledElementKey 属性。三者都读，扩展属性优先。
        //
        // 只读扩展属性的后果不是"少个功能"：任何用 Camunda Modeler / Flowable 导出的
        // 流程里 calledElement 都是子元素，导入本引擎后 calledElementKey 为 null，
        // 启动时抛"被调流程不存在" —— 而真正的原因是这一行解析器没读子元素。
        node.setCalledElementKey(StringUtil.firstNonBlank(extension(element, "calledElementKey"),
                StringUtil.firstNonBlank(extension(element, "calledElement"),
                        childText(element, "calledElement"))));
        node.setResultExpression(extension(element, "resultExpression"));
        node.setResultVariable(stringExtension(element, "resultVariable"));

        // ---- 业务规则任务（第 24 轮）----
        node.setDecisionRef(stringExtension(element, "decisionRef"));
        node.setDecisionRefBinding(stringExtension(element, "decisionRefBinding"));
        node.setDecisionRefVersion(stringExtension(element, "decisionRefVersion"));
        node.setMapDecisionResult(stringExtension(element, "mapDecisionResult"));

        // ---- 多实例（BPMN 的 multiInstanceLoopCharacteristics 是子元素，不是属性）----
        Element loop = childElement(element, "multiInstanceLoopCharacteristics");
        if (loop != null) {
            node.setMultiInstance(true);
            node.setSequential("true".equalsIgnoreCase(loop.getAttribute("isSequential")));
            node.setLoopCardinality(childText(loop, "loopCardinality"));
            node.setCompletionCondition(childText(loop, "completionCondition"));
            // collection 与 loopCardinality 二选一（校验器会拦下同时配的情况）。
            // elementVariable 只在配了 collection 时才有意义：它给当前元素起名，
            // 办理表达式靠 ${那个名字} 引用。collection 单独配（不配 elementVariable）
            // 是合法的，语义退化成"按集合大小展开"，不绑元素
            node.setLoopCollection(childText(loop, "collection"));
            node.setLoopElement(childText(loop, "elementVariable"));
            // 办理人列表是 zifang 扩展（标准 BPMN 没有对应位置）：
            // 值是流程变量里的一个集合，逐实例派人时用 ${loopAssignee} 引用
            node.setLoopAssignees(extension(element, "loopAssignees"));
        }

        // ---- 错误边界事件：errorRef 取自 errorEventDefinition 子元素 ----
        // 注意不能放进上面的 if (loop != null) 里：边界事件没有多实例子元素，
        // 放进去就意味着它永远解析不到自己挂在谁身上（曾这么错过一次）。
        node.setAttachedToRef(attr(element, "attachedToRef"));
        Element errorDef = childElement(element, "errorEventDefinition");
        if (errorDef != null) {
            node.setErrorCode(errorDef.getAttribute("errorRef"));
        }
        // ---- 补偿（第 37 轮）----
        // isForCompensation 在活动元素上，compensateEventDefinition 在边界事件内部。
        // 两个都不是 zifang 扩展，是标准 BPMN 的属性/子元素，所以读 attr 与 childElement。
        if ("true".equalsIgnoreCase(attr(element, "isForCompensation"))) {
            node.getProperties().put(WfNode.PROPERTY_FOR_COMPENSATION, Boolean.TRUE);
        }
        Element compensateDef = childElement(element, "compensateEventDefinition");
        if (compensateDef != null) {
            if (resolved == WfNodeType.THROW_EVENT) {
                node.getProperties().put(WfNode.PROPERTY_COMPENSATION_THROW, Boolean.TRUE);
            } else {
                node.getProperties().put(WfNode.PROPERTY_COMPENSATION_BOUNDARY, Boolean.TRUE);
            }
            String activityRef = attr(compensateDef, "activityRef");
            if (activityRef != null) {
                node.getProperties().put(WfNode.PROPERTY_COMPENSATION_ACTIVITY_REF, activityRef);
            }
        }
        parseTimerDefinition(element, node);
        parseEventDefinition(element, node);

        // ---- 链接事件：配对键取自元素自己的 @name ----
        // BPMN 2.0 的 XSD 里 link 事件的 name 既是显示名也是配对键，没有
        // <linkEventDefinition> 子元素（那是它继承来的抽象基类，实例里不出现）。
        // 所以这里读 @name 而不是探测子元素。
        //
        // 存进 linkName 而不复用上面那个 node.setName(...)：那份是显示用的，
        // 这一份是引擎配对用的，两个用途不能共用一个槽位（理由见 WfNode#linkName）。
        // 只在这两个类型上写，其余节点该字段恒为 null —— "属性必须数据真具备"。
        if (resolved == WfNodeType.LINK_THROW || resolved == WfNodeType.LINK_CATCH) {
            node.setLinkName(attr(element, "name"));
        }

        node.setDueDateDuration(extension(element, "dueDate"));

        String priority = extension(element, "priority");
        if (priority != null) {
            try {
                node.setPriority(Integer.parseInt(priority.trim()));
            } catch (NumberFormatException ignored) {
                // 优先级非法时保留默认值，不让一条脏属性毁掉整份定义
            }
        }

        node.setTopic(extension(element, "topic"));
        // 复杂网关的判别变量。读 zifang:caseVariable 与 camunda:caseExpression 两种写法：
        // Camunda 导出的是后者，照搬过来不被识别的话用户会以为"不支持复杂网关"
        node.setCaseVariable(StringUtil.firstNonBlank(
                extension(element, "caseVariable"),
                camundaAttribute(element, "caseExpression")));
        // 复杂网关的汇合方式。与 caseVariable 一样读两种前缀：
        // 它同样是"Camunda 建模器上有、导出时可能留下"的扩展。
        node.setComplexJoin(StringUtil.firstNonBlank(
                extension(element, "complexJoin"),
                camundaAttribute(element, "complexJoin")));
        // 阈值同样读两种前缀。Camunda 那边其实用不上这个名字（BPMN 规范的
        // activationCondition 在 Camunda 里不执行），但同一份建模工具的导出习惯
        // 摆在那里，两个前缀都认的成本是一行，而漏认的成本是"配了不生效"
        node.setActivationCondition(StringUtil.firstNonBlank(
                extension(element, "activationCondition"),
                camundaAttribute(element, "activationCondition")));
        // 异步两个方向都读 zifang: 与 camunda: 两个前缀：Camunda 导出的模型带的是
        // camunda:asyncBefore，照搬过来却因为前缀不同而不被识别，用户会以为
        // "z-wf 不支持异步" —— 而它其实支持。async 是 Camunda 里最常被直接沿用的扩展之一。
        node.setAsyncBefore(booleanExtension(element, "asyncBefore"));
        node.setAsyncAfter(booleanExtension(element, "asyncAfter"));
        // exclusive 的默认值是 **true**（Camunda：异步续跑与定时器默认都互斥），
        // 所以不能直接用 booleanExtension —— 它把「没配」和「配成 false」都读成 false。
        // 这里取 Boolean：只有真的写了才覆盖默认值。
        node.setExclusive(booleanOrDefault(element, "exclusive", true));
        // 记「写过」而不是记值：值已经落在字段上了，而这里要回答的是
        // 另一个问题 —— 作者到底有没有把这个属性写出来过（见常量注释）
        if (exclusiveWritten(element)) {
            node.getProperties().put(PROPERTY_EXCLUSIVE_WRITTEN, Boolean.TRUE);
        }
        node.setCandidateUsers(splitList(extension(element, "candidateUsers")));
        node.setCandidateGroups(splitList(extension(element, "candidateGroups")));
        node.setRequiredVariables(splitList(extension(element, "requiredVariables")));

        return node;
    }

    /**
     * 解析 {@code conditionalEventDefinition}。
     *
     * <p><b>条件与事件定义是"叠加"关系而不是"二选一"</b>：
     * BPMN 里 {@code <intermediateCatchEvent>} 只挂一种事件定义，
     * 但本仓把它当成「在消息 / 信号 / 定时器之上再加一道门槛」——
     * 条件式事件在真实流程里的用法几乎都是「超时 3 天<b>而且</b>金额超过 1 万才提醒」，
     * 那个「而且」需要事件类型与条件并存，照 BPMN 的互斥规则写不出来。
     *
     * <p>所以挂了两者时**不报错**：报错等于逼作者二选一，而二选一的结果
     * 是"要么没条件、要么没有事件类型" —— 两种都答非所问。
     * 互斥仍然是隐含的（conditional 不带任何事件类型时，部署期由
     * {@code PROPERTY_EVENT_MISSING_REF} 那条路报出来）。
     */
    private void parseConditionalDefinition(Element element, WfNode node) {
        Element conditionalDef = childElement(element, "conditionalEventDefinition");
        if (conditionalDef == null) {
            return;
        }
        String condition = childText(conditionalDef, "condition");
        if (condition == null || condition.trim().isEmpty()) {
            // 留痕而不是留空：条件事件没有条件 = 这一格永远等不到，
            // 而报出来的错必须指向"你忘了写 <condition>"而不是"事件定义不完整"
            node.getProperties().put(PROPERTY_EVENT_CONDITION_EMPTY, "conditionalEventDefinition");
            return;
        }
        node.getProperties().put(PROPERTY_EVENT_CONDITION, condition.trim());
    }

    /**
     * 解析 {@code messageEventDefinition} / {@code signalEventDefinition}。
     *
     * <p>两者互斥，同时出现时按 properties 记下来交校验器报错 —— 静默挑一个
     * 会让作者以为自己写的那条生效了。
     *
     * <p>{@code cancelActivity="false"}（非中断）已支持（第 12 轮）：触发时不搬宿主
     * token，另起一条从边界出发的并行分支，两者在下游汇合点碰头。
     */
    private void parseEventDefinition(Element element, WfNode node) {
        Element messageDef = childElement(element, "messageEventDefinition");
        Element signalDef = childElement(element, "signalEventDefinition");
        parseConditionalDefinition(element, node);
        if (messageDef != null) {
            node.setMessageName(messageDef.getAttribute("messageRef"));
            if (node.getMessageName() == null || node.getMessageName().trim().isEmpty()) {
                // 留痕而不是留空：校验期好报"缺 messageRef"。
                // 只留空值的话节点会被当成"没有触发条件"，报出来的错指向不了
                // 他真正写错的那一处（author 以为自己写了消息边界）
                node.getProperties().put(PROPERTY_EVENT_MISSING_REF,
                        "messageEventDefinition");
            }
        }
        if (signalDef != null) {
            node.setSignalName(signalDef.getAttribute("signalRef"));
            if (node.getSignalName() == null || node.getSignalName().trim().isEmpty()) {
                node.getProperties().put(PROPERTY_EVENT_MISSING_REF,
                        "signalEventDefinition");
            }
        }
        if (messageDef != null && signalDef != null) {
            node.getProperties().put(PROPERTY_EVENT_CONFLICT,
                    "messageEventDefinition 与 signalEventDefinition 同时出现");
        }
        parseEscalationDefinition(element, node);
        // cancelActivity / parallelMultiple 是**属性**（不是子元素），
        // 默认值分别是 true 与 false，只有显式写了才非默认。
        // 不写就保持默认而不是记成"false"：只有显式写的非默认值才需要被校验器看见
        if ("false".equals(String.valueOf(element.getAttribute("cancelActivity")).trim())) {
            node.setNonInterrupting(true);
        }
        if ("true".equals(String.valueOf(element.getAttribute("parallelMultiple")).trim())) {
            node.setParallelMultiple(true);
        }
    }

    /**
     * 解析 {@code escalationEventDefinition}。
     *
     * <p>只取 {@code escalationRef} 当匹配键，<b>不解析 {@code <escalation>} 元素</b>
     * （它只是被引用的一个定义，本实现不需要它承载语义）。
     *
     * <p>与消息/信号同样互斥：同时配了就在校验期报错，而不是这里挑一个。
     * 升级与信号长得像（都是广播、都是按名字匹配），但**后果相反** ——
     * 升级要动待办、换人办；信号只是叫醒一条分支。
     */
    private void parseEscalationDefinition(Element element, WfNode node) {
        Element escalationDef = childElement(element, "escalationEventDefinition");
        if (escalationDef == null) {
            return;
        }
        node.setEscalationCode(escalationDef.getAttribute("escalationRef"));
        if (node.getEscalationCode() == null || node.getEscalationCode().trim().isEmpty()) {
            // 与消息/信号同一条处理：留痕而不是留空值，
            // 否则校验器看到的是"没有事件定义"，报出来的错指向不了他写错的那一处
            node.getProperties().put(PROPERTY_EVENT_MISSING_REF,
                    "escalationEventDefinition");
        }
        if (node.isMessageEvent() || node.isSignalEvent()) {
            node.getProperties().put(PROPERTY_EVENT_CONFLICT,
                    "escalationEventDefinition 与 message/signalEventDefinition 同时出现");
        }
        if (node.isTimerBoundary()) {
            // 这一条不是"顺手加上"：isTimerBoundary() 只看 timerType 有没有被设，
            // 而 WfContext#startTimerJobs 里 escalation 走的是订阅型分支（duedate 留空）。
            // 两个判定看的是同一个节点的不同字段，于是**升级边界上配了定时器
            // 会得到一个既不报错、也不到期的哑定时器** ——
            // 校验期按定时器边界验（放行），运行期按升级订阅建 job（timerExpression 被丢掉）。
            // 作者写"超时 3 天没办就升级"，跑三天什么也不会发生，而且流程图上看不出异常。
            // 所以这里记冲突交校验器报错，而不是等运行期再发现。
            node.getProperties().put(PROPERTY_EVENT_CONFLICT,
                    "escalationEventDefinition 与 timerEventDefinition 同时出现。"
                            + "本实现的升级边界只由「抛升级事件」或 WfRuntimeService#escalate 触发，"
                            + "不支持 Camunda 的 escalationTimer（到期自动升级）："
                            + "到期与按名字触发是两种触发时刻，塞进同一个 job 会逼触发方去猜"
                            + "「这条是不是已经到期了」（见 WfJobType#EVENT_TIMER 同源的理由）");
        }
    }

    /**
     * 解析定时器边界事件的 {@code timerEventDefinition}。
     *
     * <p>三种子元素在 BPMN 里互斥。这里按固定顺序探测而不是"哪个先出现用哪个"，
     * 是为了让"同时写了两个"这种情况被解析层记下来（存进 properties），
     * 校验器据此报错 —— 静默挑一个会让作者以为自己写的那条生效了。
     */
    private void parseTimerDefinition(Element element, WfNode node) {
        Element timerDef = childElement(element, "timerEventDefinition");
        if (timerDef == null) {
            return;
        }
        WfTimerType found = null;
        String foundText = null;
        for (WfTimerType type : WfTimerType.values()) {
            String text = childText(timerDef, type.getElementName());
            if (text == null || text.trim().isEmpty()) {
                continue;
            }
            if (found == null) {
                found = type;
                foundText = text.trim();
            } else {
                // 记下来但不改 node：交给校验器去报，解析层不替作者做选择
                node.getProperties().put(PROPERTY_TIMER_CONFLICT,
                        type.getElementName() + " 与 " + found.getElementName());
            }
        }
        node.setTimerType(found);
        node.setTimerExpression(foundText);
    }

    /**
     * 解析 sequenceFlow。
     */
    private WfFlow parseFlow(Element element) {
        WfFlow flow = new WfFlow();
        flow.setId(attr(element, "id"));
        flow.setName(attr(element, "name"));
        flow.setSourceRef(attr(element, "sourceRef"));
        flow.setTargetRef(attr(element, "targetRef"));

        if (flow.getSourceRef() == null || flow.getTargetRef() == null) {
            return null;
        }

        // 条件表达式：BPMN 2.0 允许 <conditionExpression> 元素或 condExpression 扩展属性
        String condition = textOfChild(element, "conditionExpression");
        if (condition == null || condition.trim().isEmpty()) {
            condition = extension(element, "conditionExpression");
        }
        if (condition != null) {
            flow.setConditionExpression(condition.trim());
        }

        // 复杂网关出线的匹配值
        String caseValue = extension(element, "caseValue");
        if (caseValue != null) {
            flow.setCaseValue(caseValue.trim());
        }

        // 默认流：BPMN 用 sequenceFlow 上的 attribute/子元素，z-wf 同时接受扩展属性
        String def = extension(element, "defaultFlow");
        if (def == null) {
            def = attr(element, "default");
        }
        if (def == null) {
            // <conditionExpression> 上带 default="true" 也是常见写法
            Element cond = firstChild(element, "conditionExpression");
            def = cond == null ? null : attr(cond, "default");
        }
        flow.setDefaultFlow("true".equalsIgnoreCase(def));

        return flow;
    }

    /**
     * 节点类型归一：扩展属性 {@code zifang:type} 优先，其次按元素名。
     *
     * <p>中间事件（intermediateThrow/Catch）本引擎没有独立行为，归到 {@link WfNodeType#TASK}。
     */
    /** 取直接子元素；不存在返回 null。 */
    private Element childElement(Element parent, String tagName) {
        if (parent == null) {
            return null;
        }
        org.w3c.dom.NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            org.w3c.dom.Node child = children.item(i);
            if (child.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE
                    && tagName.equals(child.getNodeName())) {
                return (Element) child;
            }
        }
        return null;
    }

    /** 取子元素文本；不存在或为空返回 null。 */
    private String childText(Element parent, String tagName) {
        Element child = childElement(parent, tagName);
        if (child == null) {
            return null;
        }
        String text = child.getTextContent();
        return text == null || text.trim().isEmpty() ? null : text.trim();
    }

    private WfNodeType resolveType(String elementTag, String override) {
        if (override != null && !override.trim().isEmpty()) {
            WfNodeType explicit = WfNodeType.parse(override);
            if (explicit != null) {
                return explicit;
            }
        }
        return WfNodeType.fromBpmn(elementTag);
    }

    // ==================== DOM 辅助 ====================

    /**
     * 按本地名取后代元素（先试命名空间，失败则宽松匹配）。
     */
    private List<Element> elements(Element parent, String localName) {
        List<Element> result = new ArrayList<>();
        NodeList list = parent.getElementsByTagNameNS(BPMN_NS, localName);
        if (list == null || list.getLength() == 0) {
            list = parent.getElementsByTagName(localName);
        }
        if (list != null) {
            for (int i = 0; i < list.getLength(); i++) {
                result.add((Element) list.item(i));
            }
        }
        return result;
    }

    private Element firstChild(Element parent, String localName) {
        List<Element> found = elements(parent, localName);
        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * 读取子元素的文本内容（trim 后）。
     */
    private String textOfChild(Element parent, String localName) {
        Element child = firstChild(parent, localName);
        if (child == null) {
            return null;
        }
        String text = child.getTextContent();
        return text == null ? null : text.trim();
    }

    /**
     * 是否为 parent 的直接子元素。
     * <p>作用：subProcess 内部的节点、boundaryEvent 挂载的节点都不应被当成流程主图的节点。
     */
    private boolean isDirectChildOf(Element parent, Element candidate) {
        Node node = candidate.getParentNode();
        while (node != null && node.getNodeType() == Node.ELEMENT_NODE) {
            if (node == parent) {
                return true;
            }
            node = node.getParentNode();
        }
        return false;
    }

    /**
     * 取元素的直接父元素。
     *
     * <p>与 {@link #isDirectChildOf} 的区别：那个方法判的是"祖先链里有没有它"
     * （名字里的 direct 有误导性），这里要的是"紧挨着的那个父元素"，
     * 用来区分"流程主图的节点"与"嵌在容器里的节点"。
     */
    private Element parentElement(Element candidate) {
        Node node = candidate.getParentNode();
        return node != null && node.getNodeType() == Node.ELEMENT_NODE ? (Element) node : null;
    }

    /** 容器元素可能没写 id，退回元素名，至少能让人看出是"嵌在什么里面"。 */
    private String parentId(Element parent) {
        String id = parent.getAttribute("id");
        return isBlank(id) ? "<" + parent.getTagName() + ">" : id;
    }

    private static boolean isBlank(String value) {
        return StringUtil.isBlank(value);
    }

    private String attr(Element element, String name) {
        if (element == null) {
            return null;
        }
        String value = element.getAttribute(name);
        if (value == null || value.trim().isEmpty()) {
            // 命名空间感知下 getAttribute("id") 仍可用（无前缀属性），但保险起见再试本地名查找
            return value == null || value.trim().isEmpty() ? null : value.trim();
        }
        return value.trim();
    }

    /**
     * 读取扩展属性：先试 {@code zifang:xxx}，再试 {@code zifang_xxx}。
     */
    private String extension(Element element, String name) {
        if (element == null) {
            return null;
        }
        String namespaced = element.getAttributeNS(EXT_NS, name);
        if (namespaced != null && !namespaced.trim().isEmpty()) {
            return namespaced.trim();
        }
        String prefixed = element.getAttribute(EXT_NS.equals(element.getNamespaceURI())
                ? name : "zifang:" + name);
        if (prefixed != null && !prefixed.trim().isEmpty()) {
            return prefixed.trim();
        }
        String underscored = element.getAttribute(EXT_PREFIX + name);
        if (underscored != null && !underscored.trim().isEmpty()) {
            return underscored.trim();
        }
        return null;
    }

    /**
     * 读 {@code camunda:} 前缀的属性。
     *
     * <p>与 {@link #extension} 分开而不是合并：{@code extension} 的三条查找路径里
     * 有一条是 {@code zifang_xxx} 下划线写法，camunda 没有对应约定，
     * 混进去会让"zifang:xxx"意外命中 camunda 属性。
     */
    /**
     * 字符串型扩展属性：先试 zifang 前缀，再试 camunda 前缀。
     *
     * <p>与 {@link #extension} 分开是因为 {@code extension} 只认 zifang 那三条路径
     * （命名空间 / {@code zifang:} / {@code zifang_}），而<b>Camunda 导出的模型里
     * 同一个属性写的是 {@code camunda: 前缀</b>。两者只差前缀，于是照搬过来的
     * {@code <scriptTask camunda:resultVariable="x">} 会被读成"没配"——
     * 脚本照常求值、流程照常穿透，只有"结果写到哪"静默失效，没有任何报错。
     *
     * <p>刻意<b>只给确实同名的那几个属性</b>用这个方法。Camunda 的 delegate 写作
     * {@code camunda:class}（本仓叫 {@code zifang:delegateClass}），名字都不同，
     * 那是另一件事，硬凑到一起只会让"配没配"更难判断。
     */
    private String stringExtension(Element element, String name) {
        String value = extension(element, name);
        return value != null ? value : camundaAttribute(element, name);
    }

    private String camundaAttribute(Element element, String name) {
        if (element == null) {
            return null;
        }
        String namespaced = element.getAttributeNS(CAMUNDA_NS, name);
        if (namespaced != null && !namespaced.trim().isEmpty()) {
            return namespaced.trim();
        }
        String prefixed = element.getAttribute("camunda:" + name);
        return prefixed == null || prefixed.trim().isEmpty() ? null : prefixed.trim();
    }

    /**
     * 读布尔型扩展属性：先试 zifang 前缀，再试 camunda 前缀。
     *
     * <p>只认 {@code "true"}（不分大小写）。其它值一律当没配 —— 写
     * {@code asyncBefore="1"} 或 {@code =""} 的人多半是想开，但如果因此报部署错误，
     * 那会在迁移别人的模型时把一整批本来能跑的流程全挡下来，而挡的理由是
     * 一个拼写。真的想要严格校验应该由 {@code WfDefinitionValidator} 报，而不是解析器抛。
     */
    private boolean booleanExtension(Element element, String name) {
        String value = extension(element, name);
        if (value == null) {
            value = camundaAttribute(element, name);
        }
        return "true".equalsIgnoreCase(value == null ? null : value.trim());
    }

    /**
     * 同 {@link #booleanExtension}，但**保留"没配"与"配成 false"的区别**。
     *
     * <p>只有默认值为 {@code true} 的属性能这么读：
     * {@code booleanExtension} 把两者一律读成 {@code false}，
     * 用在 {@code exclusive} 上会让「没写」和「显式写 false」完全等价 ——
     * 而 Camunda 的默认值恰恰是 {@code true}，
     * 那样读等于对没写这个属性的模型（绝大多数）反向执行了它的语义。
     *
     * <p>只认 {@code "false"} 作为关闭：写了别的值（{@code "0"}、空串）按默认值算，
     * 与 {@code booleanExtension}「只认 true」的宽松口径一致。
     */
    private boolean booleanOrDefault(Element element, String name, boolean defaultValue) {
        String value = extension(element, name);
        if (value == null) {
            value = camundaAttribute(element, name);
        }
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        if ("false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        return defaultValue;
    }

    /**
     * 布尔扩展属性是否<b>被显式写过</b>（不分前缀）。
     *
     * <p>与 {@link #booleanOrDefault} 的区别是它不解释值，只回答"写没写" ——
     * 默认值为 true 的属性需要靠它把"没写"与"写了 true"分开。
     */
    private boolean exclusiveWritten(Element element) {
        String value = extension(element, "exclusive");
        if (value == null) {
            value = camundaAttribute(element, "exclusive");
        }
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 逗号分隔列表 → 字符串数组（去空白、去空项）。
     */
    private List<String> splitList(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        for (String part : Arrays.asList(raw.split(","))) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

}
