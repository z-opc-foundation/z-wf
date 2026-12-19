package com.zifang.z.wf.core.service;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zifang.z.wf.core.definition.WfDefinition;
import com.zifang.z.wf.core.definition.WfDefinitionException;
import com.zifang.z.wf.core.definition.WfFlow;
import com.zifang.z.wf.core.definition.WfNode;
import com.zifang.z.wf.core.definition.WfNodeType;
import com.zifang.z.wf.core.definition.WfTimerSupport;
import com.zifang.z.wf.core.definition.WfTimerType;
import com.zifang.z.wf.core.engine.WfContext;
import com.zifang.z.wf.core.engine.WfEngine;
import com.zifang.z.wf.core.engine.WfHistoryLevel;
import com.zifang.z.wf.core.engine.WfIdGenerator;
import com.zifang.z.wf.core.engine.WfMultiInstance;
import com.zifang.z.wf.core.engine.WfPendingEvent;
import com.zifang.z.wf.core.engine.WfSubProcessLauncher;
import com.zifang.z.wf.core.hook.WfHookDispatcher;
import com.zifang.z.wf.core.model.WfActivityInstance;
import com.zifang.z.wf.core.model.WfComment;
import com.zifang.z.wf.core.model.WfCompensationEntry;
import com.zifang.z.wf.core.model.WfExecution;
import com.zifang.z.wf.core.model.WfJob;
import com.zifang.z.wf.core.model.WfJobType;
import com.zifang.z.wf.core.model.WfProcessInstance;
import com.zifang.z.wf.core.model.WfProcessStatus;
import com.zifang.z.wf.core.model.WfTask;
import com.zifang.z.wf.core.persistence.WfMessageCorrelation;
import com.zifang.z.wf.core.persistence.WfPersistence;
import com.zifang.z.wf.core.persistence.WfProcessInstanceQuery;
import com.zifang.z.wf.core.persistence.WfJobQuery;
import com.zifang.z.wf.core.persistence.WfTaskQuery;
import com.zifang.util.core.lang.StringUtil;

/**
 * 运行时服务 —— 流程实例的发起 / 推进 / 挂起 / 终止。
 *
 * <p>对应 z-camuda 侧的 {@code RuntimeService}，但实现完全自研。
 * 它是<b>事务边界</b>：一次 {@code startProcessInstance} / {@code completeTask} 里
 * 引擎产生的所有 token、任务、历史都先在内存 context 里攒齐，最后统一落库。
 *
 * <p><b>为什么先攒后落</b>：如果边推进边落库，中途失败会留下"token 已前进但任务没建"的半截状态，
 * 排障时极难还原。先攒齐再一次提交，失败就整体不落（内存实现天然满足；
 * JDBC 实现由 {@link #persistAll} 在单个事务里完成）。
 *
 * <p>本类实现 {@link WfSubProcessLauncher}，因此 callActivity 有了真实行为。
 *
 * @author zifang
 */
public class WfRuntimeService implements WfSubProcessLauncher {

    private static final Logger log = LoggerFactory.getLogger(WfRuntimeService.class);

    /**
     * 一次事务收口里最多投递多少条抛事件。
     *
     * <p>正常流程里 0–2 条。超过这个数说明两个流程在互相抛事件、彼此唤醒，
     * 那是流程设计问题：引擎该停下来并说清楚，而不是把线程耗死。
     */
    private static final int MAX_PENDING_EVENT_DRAIN = 100;

    /**
     * 待投递事件的队列。<b>按线程隔离</b>（不是 service 字段上的共享队列）。
     *
     * <p>为什么按线程：投递是<b>同步嵌套</b>的 —— {@code deliverPendingEvent} 里调的
     * {@code broadcastSignal} 会一路走到别的流程的 {@code finishTransaction}，
     * 那时它是内层调用。用 service 上的共享字段就得再加一把锁，
     * 而锁的粒度与嵌套深度绑在一起，越想越容易漏。
     * 按线程各管各的，嵌套调用自然落在同一个队列里，语义直白得多。
     *
     * <p>也正因为同线程共享，这个队列是「**本次调用链的**待发事件」而不是全局的：
     * 请求结束后它必为空（发完或抛异常时清空），不会把事件带到下一次请求里。
     */
    private final ThreadLocal<List<WfPendingEvent>> pendingEventQueue =
            ThreadLocal.withInitial(ArrayList::new);

    /** 当前线程的投递嵌套深度：0 表示"我就是那个 drainer"。 */
    private final ThreadLocal<int[]> pendingDrainDepth =
            ThreadLocal.withInitial(() -> new int[1]);

    /** 子实例 id 在父流程变量里的存放前缀，键为 callActivity 节点 id。 */
    public static final String SUB_INSTANCE_PREFIX = "__wf_sub_";

    /** 子流程结果在父流程变量里的固定名（未配 resultExpression 时也写入）。 */
    public static final String SUB_RESULT_VARIABLE = "__wf_sub_result";

    /** 被调流程实例 id 在父流程变量里的固定名。 */
    public static final String SUB_INSTANCE_VARIABLE = "__wf_sub_instance";

    private final WfRepositoryService repositoryService;

    private final WfPersistence persistence;

    private final WfEngine engine;

    private final WfHookDispatcher hookDispatcher;

    private final WfIdGenerator idGenerator;

    /**
     * 历史故障记录器（第 40 轮；第 41 轮又挂了一处写入点）。
     *
     * <p>与 {@code WfJobService} / {@code WfExternalTaskService} 里的同名字段同一个理由：
     * 它只依赖 {@code persistence}，不值得为它加一个构造参数 ——
     * 而 {@code WfRuntimeService} 的构造调用点遍布测试与配置类。
     * 放在 5 参构造里就地 new，两个构造器都不用改，调用方更是一个不用动。
     */
    private final WfHistoricIncidentService incidentHistory;

    /**
     * 历史级别（第 42 轮）。决定「活动轨迹」与「评论留痕」还记不记。
     *
     * <p>旧构造器一律给 {@link WfHistoryLevel#DEFAULT} —— 那是本特性引入之前的行为，
     * 也就是默认档必须等于的基线。生产上由 {@code WfAutoConfiguration} 走 6 参那个。
     */
    private final WfHistoryLevel historyLevel;

    /**
     * 按变量值查流程实例的服务（第 43 轮）。
     *
     * <p>与 {@code incidentHistory} 同一个理由：只依赖 {@code persistence}，
     * 不值得为它加一个构造参数 —— 而本类的构造调用点有七十多处。
     * 就地 new，两个构造器都不用改。
     */
    private final WfProcessQueryService processQueryService;

    public WfRuntimeService(WfRepositoryService repositoryService,
                            WfPersistence persistence,
                            WfEngine engine,
                            WfHookDispatcher hookDispatcher) {
        this(repositoryService, persistence, engine, hookDispatcher,
                new WfIdGenerator.DefaultWfIdGenerator());
    }

    public WfRuntimeService(WfRepositoryService repositoryService,
                            WfPersistence persistence,
                            WfEngine engine,
                            WfHookDispatcher hookDispatcher,
                            WfIdGenerator idGenerator) {
        this(repositoryService, persistence, engine, hookDispatcher, idGenerator,
                WfHistoryLevel.DEFAULT);
    }

    public WfRuntimeService(WfRepositoryService repositoryService,
                            WfPersistence persistence,
                            WfEngine engine,
                            WfHookDispatcher hookDispatcher,
                            WfIdGenerator idGenerator,
                            WfHistoryLevel historyLevel) {
        this.repositoryService = repositoryService;
        this.persistence = persistence;
        this.engine = engine;
        this.hookDispatcher = hookDispatcher;
        this.idGenerator = idGenerator;
        this.incidentHistory = new WfHistoricIncidentService(persistence);
        this.historyLevel = historyLevel == null ? WfHistoryLevel.DEFAULT : historyLevel;
        this.processQueryService = new WfProcessQueryService(persistence);
    }

    // ==================== 发起 ====================

    /**
     * 启动流程实例（用最新版本定义）。
     *
     * @return 流程实例 ID；被钩子否决时返回 {@code null}
     */
    public String startProcessInstance(String definitionKey, String businessKey, String userId,
                                       Map<String, Object> variables) {
        return startProcessInstance(definitionKey, null, businessKey, userId, null, variables);
    }

    /**
     * 启动流程实例。
     *
     * @param version  指定版本；{@code null} = 最新
     * @return 流程实例 ID；被钩子否决时返回 {@code null}
     */
    public String startProcessInstance(String definitionKey, Integer version, String businessKey,
                                       String userId, String deptId, Map<String, Object> variables) {
        WfDefinition definition = repositoryService.getDefinitionOrLatest(definitionKey, version);
        return startProcessInstance(definition, businessKey, userId, deptId, variables);
    }

    /**
     * 启动<b>默认</b>流程实例 —— 调用方不知道 key 时的入口。
     *
     * <p>没有这一条时，「发起审批」这个入口就得把某个 key 写死在业务代码里，
     * 换流程要改代码重新发布；改成配置就意味着引擎要能回答「默认是哪个」，
     * 也就是 {@code WfRepositoryService#getDefaultDefinition}。
     *
     * <p><b>三种失败分开报，且都带上可执行的下一步</b>：
     * 一个笼统的「启动失败」让人分不清是「没配默认」「默认被停用了」
     * 还是「默认那条被删了又重建了」—— 三者的处置完全不同。
     * 所以这里不静默回退到「随便起一个有 key 的流程」：
     * 那会让「默认」这个配置形同虚设，且没人发现。
     *
     * @return 流程实例 ID；被钩子否决时返回 {@code null}
     * @throws WfDefinitionException 从没设过默认，或默认那条已停用 / 已不存在
     */
    public String startDefaultProcessInstance(String businessKey, String userId, String deptId,
                                              Map<String, Object> variables) {
        WfDefinition target = repositoryService.getDefaultDefinition();
        if (target == null) {
            List<String> keys = new ArrayList<>();
            for (WfDefinition each : repositoryService.getAllDefinitions()) {
                keys.add(each.getKey());
            }
            throw new WfDefinitionException("尚未设置默认流程定义，无法按默认发起。"
                    + "请先调用 WfRepositoryService#setDefaultDefinition(key, version)。"
                    + "当前已部署的流程 key: " + keys);
        }
        if (target.isSuspended()) {
            // setDefaultDefinition 当初就拒了停用的定义，这里还能撞上，
            // 只可能是「设成默认之后又被停用了」。而停用并不取消默认标记
            // —— 取消默认是一次显式的运营决策，不该由停用顺手带走。
            throw new WfDefinitionException("默认流程定义 [" + target.getKey() + ":"
                    + target.getVersion() + "] 已停用，无法发起。"
                    + "请先 WfRepositoryService#activateDefinition 启用它，"
                    + "或把默认改到别的版本（setDefaultDefinition）");
        }
        return startProcessInstance(target, businessKey, userId, deptId, variables);
    }

    /**
     * 启动流程实例（定义对象已知）。
     *
     * @return 流程实例 ID；被钩子否决时返回 {@code null}
     */
    public String startProcessInstance(WfDefinition definition, String businessKey, String userId,
                                       String deptId, Map<String, Object> variables) {
        return startProcessInstance(definition, null, businessKey, userId, deptId, variables);
    }

    /**
     * 从指定起始节点启动。
     *
     * <p>{@code startNode} 传 {@code null} 表示走无条件入口（{@link WfDefinition#startNode}）。
     * 不做成两个各写一遍的方法，是因为"建实例 → 钩子 → 落库 → 终态判定 → 后置钩子"
     * 这一整套有 5 步，抄一遍就多一处将来只改一边的可能。
     */
    public String startProcessInstance(WfDefinition definition, WfNode startNode,
                                       String businessKey, String userId,
                                       String deptId, Map<String, Object> variables) {
        // ---- 0. 定义必须已落库，否则启动即制造一个永远推不动的死实例 ----
        // 流程一旦停在等待态，后续 completeTask / advance 都要靠 definitionKey+version
        // 从仓储重新载入定义；没 deploy 过的定义拿不回来，于是每推进一步都报
        // "流程定义不存在"。而这个错误出现在**完全不同的调用点**上，
        // 启动时一切正常、待办也建出来了，很难联想到是启动姿势的问题。
        // 所以在这里就挡掉，并说清楚正确用法。
        WfDefinition persisted = repositoryService.findPersisted(definition.getKey(),
                definition.getVersion());
        if (persisted == null) {
            throw new WfDefinitionException("流程定义 [" + definition.getKey()
                    + "] 尚未部署，无法启动。实例一旦停在等待态就再也推不动了，"
                    + "请先调用 WfRepositoryService#deploy 部署该定义");
        }

        // ---- 0.5 停用的版本不能再接新单 ----
        // 判据取 **persisted** 那一份而不是入参 definition：调用方手里的定义对象可能
        // 是停用之前取的，带着过期的 suspended=false，拿它判等于这道闸门形同虚设。
        // 已在跑的实例不受影响，停用只挡新启动 —— 这是"下架老版本"和"终止在跑的"两件事。
        if (persisted.isSuspended()) {
            throw new WfDefinitionException("流程定义 [" + definition.getKey() + ":"
                    + definition.getVersion() + "] 已停用，不能启动新实例。"
                    + "如需恢复请调用 WfRepositoryService#activateDefinition");
        }

        // ---- 1. 前置钩子（可否决）----
        if (!hookDispatcher.fireBeforeStart(definition.getKey(), variables)) {
            log.info("流程启动被钩子否决: {}", definition.getKey());
            return null;
        }

        // ---- 2. 建实例 ----
        WfProcessInstance instance = new WfProcessInstance(
                idGenerator.nextProcessInstanceId(),
                definition.getKey(),
                definition.getKey() + ":" + definition.getVersion());
        instance.setDefinitionVersion(definition.getVersion());
        instance.setBusinessKey(businessKey);
        instance.setStartUserId(userId);
        instance.setStartDeptId(deptId);
        instance.setCategory(definition.getCategory());
        instance.setStatus(WfProcessStatus.ACTIVE);
        instance.setStartTime(new Date());
        if (variables != null) {
            instance.setVariables(new HashMap<>(variables));
        }

        // ---- 3. 引擎推进 ----
        WfContext context = newContext(definition, instance, null);
        context.setAuthenticatedUserId(userId);
        context.setSubProcessLauncher(this);
        engine.startAt(context, startNode == null ? definition.startNode() : startNode);

        // ---- 4. 落库 ----
        persistAll(context);
        finishTransaction(context);

        // ---- 5. 后置钩子 ----
        hookDispatcher.fireAfterStart(definition.getKey(), instance.getId(), instance.getVariables());
        if (instance.getStatus() == WfProcessStatus.COMPLETED) {
            hookDispatcher.fireComplete(definition.getKey(), instance.getId(), instance.getResult());
        }

        return instance.getId();
    }

    // ==================== 消息 / 信号启动 ====================

    /**
     * 收到消息就启动流程（不指定定义 —— 跨定义找订阅了这条消息的那个）。
     *
     * <p><b>与 {@link #triggerMessage} 是两件不同的事，别混</b>：
     * {@code triggerMessage} 唤醒<b>已经在等</b>这条消息的实例；这里创建<b>新</b>实例。
     * 一个流程实例身上可以同时挂着这两件事（消息起始 + 消息边界），
     * 收到一条消息时两个都可能发生，调用方得自己分清要哪一种。
     *
     * <p>不带版本号找定义是刻意的：触发方（另一个系统）通常只知道自己发了
     * 一条"订单已创建"，不知道也不该知道我们把这个流程部署了几个版本。
     * 若多个定义都订阅了这条消息，报错并列出是哪几个 ——
     * 静默挑一个启动的后果是"流程起来了但不是预期的那个"，而调用方看不出问题。
     *
     * @return 流程实例 ID；被钩子否决时返回 {@code null}
     */
    public String startProcessInstanceByMessage(String messageName, String businessKey,
                                                String userId, String deptId,
                                                Map<String, Object> variables) {
        return startProcessInstanceByMessage(messageName, null, businessKey, userId, deptId, variables);
    }

    /** 同上，但显式指定定义 key —— 跨定义查找有歧义时用它消除歧义。 */
    public String startProcessInstanceByMessage(String messageName, String definitionKey,
                                                String businessKey, String userId,
                                                String deptId, Map<String, Object> variables) {
        WfDefinition definition = resolveEventStartDefinition(messageName, definitionKey, true);
        WfNode startNode = definition.messageStartNode(messageName);
        if (startNode == null) {
            throw new WfEngineException("流程定义 [" + definition.getKey() + "] 里没有订阅消息 ["
                    + messageName + "] 的起始事件。该定义只能用无条件入口启动，"
                    + "或换一个订阅了这条消息的定义");
        }
        return startProcessInstance(definition, startNode, businessKey, userId, deptId, variables);
    }

    /** 收到信号就启动流程。语义与 {@link #startProcessInstanceByMessage} 一一对应。 */
    public String startProcessInstanceBySignal(String signalName, String businessKey,
                                               String userId, String deptId,
                                               Map<String, Object> variables) {
        return startProcessInstanceBySignal(signalName, null, businessKey, userId, deptId, variables);
    }

    /** 同上，但显式指定定义 key。 */
    public String startProcessInstanceBySignal(String signalName, String definitionKey,
                                               String businessKey, String userId,
                                               String deptId, Map<String, Object> variables) {
        WfDefinition definition = resolveEventStartDefinition(signalName, definitionKey, false);
        WfNode startNode = definition.signalStartNode(signalName);
        if (startNode == null) {
            throw new WfEngineException("流程定义 [" + definition.getKey() + "] 里没有订阅信号 ["
                    + signalName + "] 的起始事件。该定义只能用无条件入口启动，"
                    + "或换一个订阅了这个信号的定义");
        }
        return startProcessInstance(definition, startNode, businessKey, userId, deptId, variables);
    }

    /**
     * 找到订阅了该消息 / 信号的定义。
     *
     * <p>指定了 {@code definitionKey} 就只在这一份里找 —— 调用方显式点名时，
     * 即使别处也有同名订阅也不该在这里报歧义，那是两件事。
     *
     * <p>跨定义扫描只看<b>未被停用</b>的版本：停用是"这一版不再接新单"，
     * 让一条停用的消息起始继续接单，运维会以为自己已经下架了它。
     * 同一 key 的多个版本都订阅时取最新 —— 消息启动不带版本号，
     * "该用哪个版本"不该由触发方回答。
     */
    private WfDefinition resolveEventStartDefinition(String eventName, String definitionKey,
                                                     boolean message) {
        if (eventName == null || eventName.trim().isEmpty()) {
            throw new WfEngineException((message ? "消息" : "信号") + "名不能为空");
        }
        if (definitionKey != null && !definitionKey.trim().isEmpty()) {
            // 这里刻意**不**再查一次停用：闸门在 startProcessInstance 的 0.5 步，
            // 是所有启动路径共用的那一条。再查一遍不仅多余，还会让人以为
            // 消息启动有自己一道独立的闸门 —— 而真删掉它，行为完全一样。
            return repositoryService.getDefinitionOrLatest(definitionKey, null);
        }
        String wanted = eventName.trim();
        List<WfDefinition> hits = new ArrayList<WfDefinition>();
        for (WfDefinition each : repositoryService.getAllDefinitions()) {
            if (each == null || each.isSuspended()) {
                continue;
            }
            boolean matched = message
                    ? each.messageStartNode(wanted) != null
                    : each.signalStartNode(wanted) != null;
            if (matched) {
                hits.add(each);
            }
        }
        if (hits.isEmpty()) {
            throw new WfEngineException("没有流程订阅" + (message ? "消息" : "信号") + " [" + wanted
                    + "] 的起始事件。检查对应定义的 startEvent 上是否写了 "
                    + (message ? "messageEventDefinition" : "signalEventDefinition")
                    + " 且 messageRef/signalRef 与此一致");
        }
        if (hits.size() > 1) {
            List<String> keys = new ArrayList<String>();
            for (WfDefinition each : hits) {
                keys.add(each.getKey() + ":" + each.getVersion());
            }
            throw new WfEngineException((message ? "消息" : "信号") + " [" + wanted
                    + "] 被多个流程订阅: " + keys + "。引擎无法判断该起哪一个 —— "
                    + "请改用带 definitionKey 的重载显式指定");
        }
        return hits.get(0);
    }

    // ==================== 推进 ====================

    /**
     * 推进流程（把挂起的 token 往前推一步）。
     *
     * <p>典型用法：外部消息触发 receiveTask 后调用。
     *
     * @return 推进后的实例（可能已结束）
     */
    public WfProcessInstance advance(String processInstanceId, Map<String, Object> variables) {
        WfProcessInstance instance = requireInstance(processInstanceId);
        if (instance.getStatus() == WfProcessStatus.SUSPENDED) {
            throw new WfEngineException("流程实例已挂起，无法推进: " + processInstanceId);
        }
        if (instance.getStatus().isTerminal()) {
            log.debug("流程实例已是终态 {}，忽略推进: {}", instance.getStatus(), processInstanceId);
            return instance;
        }

        WfDefinition definition = definitionOf(instance);
        List<WfExecution> executions = persistence.findExecutionsByProcessInstance(processInstanceId);

        WfContext context = newContext(definition, instance, null);
        context.setSubProcessLauncher(this);
        context.setVariables(variables);
        // 汇合判定需要看到本实例的全部 token（含上次请求建的）
        context.setProcessExecutions(executions);

        for (WfExecution execution : executions) {
            if (execution.isActive()) {
                context.setCurrentExecution(execution);
                engine.advance(context);
            }
        }

        persistAll(context);
        finishTransaction(context);
        return instance;
    }

    /**
     * 完成一个任务并推进流程 —— 审批主路径。
     *
     * @param taskId   任务 ID
     * @param userId   办结人
     * @param comment  审批意见
     * @param variables 本次带入的变量（并入流程级变量）
     * @return 流程实例
     */
    public WfProcessInstance completeTask(String taskId, String userId, String comment,
                                          Map<String, Object> variables) {
        WfTask task = requireTask(taskId);
        if (!task.isOpen()) {
            throw new WfEngineException("任务已完成或已作废，无法重复完成: " + taskId);
        }
        if (task.isSuspended()) {
            // 单独一条而不是并进上面那句：办结是流程语义（做完就没了），
            // 挂起是运营语义（随时可恢复），调用方要做的后续动作完全不同
            throw new WfEngineException("任务已挂起，无法办结: " + taskId
                    + "。如需继续请先调用 WfTaskService#activateTask");
        }

        // 办结人必须是当前处理人（委派态看 owner）
        String handler = task.effectiveHandler();
        if (handler != null && userId != null && !handler.equals(userId)) {
            throw new WfEngineException("任务 " + taskId + " 当前处理人为 " + handler
                    + "，无权以 " + userId + " 的身份办结");
        }

        // 前置钩子（可否决）
        if (!hookDispatcher.fireBeforeComplete(taskId, userId, variables)) {
            throw new WfEngineException("任务完成被钩子否决: " + taskId);
        }

        WfProcessInstance instance = requireInstance(task.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            throw new WfEngineException("流程实例已结束，无法完成任务: " + task.getProcessInstanceId());
        }

        WfDefinition definition = definitionOf(instance);

        // ---- 1. 完成任务 ----
        task.setStatus(WfTask.Status.COMPLETED);
        task.setCompleterId(userId);
        task.setComment(comment);
        task.setEndTime(new Date());
        if (variables != null) {
            task.getVariables().putAll(variables);
        }
        task.nextRevision();
        persistence.saveTask(task);

        // ---- 2. 找 token 并推进 ----
        WfExecution execution = task.getExecutionId() != null
                ? persistence.findExecution(task.getExecutionId()) : null;
        if (execution == null) {
            List<WfExecution> all = persistence.findExecutionsByProcessInstance(instance.getId());
            for (WfExecution candidate : all) {
                if (task.getDefinitionId() != null
                        && task.getDefinitionId().equals(candidate.getActivityId())) {
                    execution = candidate;
                    break;
                }
            }
        }

        WfContext context = newContext(definition, instance, execution);
        context.setAuthenticatedUserId(userId);
        context.setSubProcessLauncher(this);
        context.setVariables(variables);
        // 审批意见交给 leave() 写成唯一那条活动记录（见 WfContext#pendingActivityOutcome）
        context.setPendingActivityOutcome(comment);
        // 汇合判定需要看到本实例的全部 token
        context.setProcessExecutions(persistence.findExecutionsByProcessInstance(instance.getId()));

        // ---- 多实例会签：办结其中一个实例，不等于这个节点办完了 ----
        // 会签节点上每个实例一个 token、一条任务。办结其中一条时若直接往下走，
        // 流程会在"还差 2 个人没批"的时候就跑到了下一节点 —— 那不是会签，那是抢占。
        if (execution != null && isMultiInstance(definition, task.getDefinitionId())) {
            if (!closeMultiInstanceIfDone(context, instance, definition,
                    task.getDefinitionId(), execution)) {
                // 会签未收口：把本 token 停在本节点，流程不往下走
                execution.setState(WfExecution.State.WAITING);
                persistAll(context);
                finishTransaction(context);
                recordActivityComplete(instance, definition, task, execution, userId, comment);
                return instance;
            }
        }

        if (execution != null) {
            engine.advance(context);
            persistAll(context);
            finishTransaction(context);
        } else {
            // 找不到 token：说明 token 状态与任务状态已经不一致（多为并发或数据损坏）。
            // 记 ERROR 并仍然保存实例，避免"任务已完成但变量没带上"的静默不一致。
            log.error("任务 {} 找不到对应 token（executionId={}），流程变量未带入",
                    taskId, task.getExecutionId());
            instance.nextRevision();
            persistence.saveProcessInstance(instance);
        }

        // ---- 3. 活动历史 ----
        // 正常路径由 leave() 统一写；这里仅在"没有 token、无法 advance"时兜底 ——
        // 那种情况下 leave 不会被调用，不写就丢了这笔历史。
        if (execution == null) {
            recordActivityComplete(instance, definition, task, null, userId, comment);
        }

        // ---- 4. 钩子 ----
        hookDispatcher.fireAfterComplete(taskId, userId, "completed");
        hookDispatcher.notifyApprovalResult(instance.getId(), instance.getDefinitionKey(),
                instance.getStartUserId(), "completed", comment);
        if (instance.getStatus() == WfProcessStatus.COMPLETED) {
            hookDispatcher.fireComplete(instance.getDefinitionKey(), instance.getId(),
                    instance.getResult());
        }

        return instance;
    }

    // ==================== 挂起 / 终止 ====================

    /**
     * 挂起流程实例。
     */
    public void suspend(String processInstanceId, String reason) {
        WfProcessInstance instance = requireInstance(processInstanceId);
        if (instance.getStatus().isTerminal()) {
            throw new WfEngineException("流程实例已结束，无法挂起: " + processInstanceId);
        }
        instance.setStatus(WfProcessStatus.SUSPENDED);
        instance.setSuspendReason(reason);
        instance.nextRevision();
        persistence.saveProcessInstance(instance);
        log.info("流程挂起: {}, 原因={}", processInstanceId, reason);
    }

    /**
     * 激活流程实例。
     */
    public void activate(String processInstanceId) {
        WfProcessInstance instance = requireInstance(processInstanceId);
        if (instance.getStatus() != WfProcessStatus.SUSPENDED) {
            log.debug("流程实例状态为 {}，无需激活: {}", instance.getStatus(), processInstanceId);
            return;
        }
        instance.setStatus(WfProcessStatus.ACTIVE);
        instance.setSuspendReason(null);
        instance.nextRevision();
        persistence.saveProcessInstance(instance);
        log.info("流程激活: {}", processInstanceId);
    }

    /**
     * 终止流程实例（外部强制终止），并作废其全部未完成任务。
     */
    public void terminate(String processInstanceId, String reason) {
        WfProcessInstance instance = requireInstance(processInstanceId);
        if (instance.getStatus().isTerminal()) {
            log.debug("流程实例已是终态 {}，忽略终止: {}", instance.getStatus(), processInstanceId);
            return;
        }
        instance.setStatus(WfProcessStatus.EXTERNALLY_TERMINATED);
        instance.setEndTime(new Date());
        instance.setDeleteReason(reason);
        instance.nextRevision();
        persistence.saveProcessInstance(instance);

        // 作废未完成任务，否则待办列表会永远挂着永远办不完的活
        int cancelled = 0;
        for (WfTask task : persistence.queryTasks(new WfTaskQuery()
                .setProcessInstanceId(processInstanceId).setOpenOnly(true))) {
            task.setStatus(WfTask.Status.CANCELLED);
            task.setEndTime(new Date());
            task.nextRevision();
            persistence.saveTask(task);
            hookDispatcher.fireDeleted(task.getId(), task.getAssignee(),
                    processInstanceId, "terminated");
            cancelled++;
        }

        // 结束全部 token
        for (WfExecution execution : persistence.findExecutionsByProcessInstance(processInstanceId)) {
            execution.setState(WfExecution.State.ENDED);
            persistence.saveExecution(execution);
        }

        // 撤掉它名下的所有 job：实例已经没了，到点的 job 会去找一个
        // 不存在的流程，把"流程早就被强制终止了"变成一条莫名其妙的执行失败
        persistence.deleteJobsByProcessInstance(processInstanceId);

        log.info("流程终止: {}, 原因={}, 作废任务 {} 个", processInstanceId, reason, cancelled);

        // 终止同样要走收尾钩子。旧实现只改状态、只打日志，一个钩子都不发 ——
        // 于是"申请人撤回""管理员终止"之后，审批人永远收不到"这单已经作废"，
        // 待办虽然消失了，但对方并不知道发生了什么，只当是自己被收回了权限。
        // 对审批系统来说，终止与正常结束一样需要通知到人。
        hookDispatcher.fireComplete(instance.getDefinitionKey(), processInstanceId, "terminated");
        hookDispatcher.notifyApprovalResult(processInstanceId, instance.getDefinitionKey(),
                instance.getStartUserId(), "terminated", reason);
        // 这里原来还有一个循环，对 CANCELLED 的任务发 fireAfterComplete。
        // 去掉有两个原因：
        // 1) 它查的正是上面作废循环刚标记的那批任务 ⇒ 同一个终止动作，
        //    每个被作废的任务会收到两次通知。按通知发短信/IM 的接入方会发两条。
        // 2) 它发的是 fireAfterComplete（"办结"），而任务是被作废的 ——
        //    审批方据此发出的"某人办结了这单"是条假消息。
        // 逐个任务的消失通知由上面的作废循环负责，流程级的由 fireComplete/notify 负责。
    }

    // ==================== 查询 ====================

    public WfProcessInstance getProcessInstance(String id) {
        return persistence.findProcessInstance(id);
    }

    /**
     * 查流程实例。
     *
     * <p>带了变量条件时走 {@link WfProcessQueryService}（第 43 轮）：
     * 过滤与分页都在 Java 里做，理由见那里的类注释。
     * <b>没带变量条件时原路交给存储层</b>，行为与本特性之前完全一致。
     */
    public List<WfProcessInstance> queryProcessInstances(WfProcessInstanceQuery query) {
        return processQueryService.list(query);
    }

    /**
     * 统计符合条件的流程实例总条数（分页组件要它算总页数）。
     *
     * <p>别用 {@code queryProcessInstances(...).size()} 代替：那拿到的是<b>当前页</b>条数。
     *
     * <p><b>与 {@link #queryProcessInstances} 必须走同一把尺子</b>（第 43 轮）：
     * 带变量条件时两边都走 {@link WfProcessQueryService} 的同一条过滤路径。
     * 各算各的话，分页器的 total 与 records 会对不上 ——
     * 那个错在界面上表现为「总共 128 条，翻到第 5 页却是空的」。
     */
    public long countProcessInstances(WfProcessInstanceQuery query) {
        return processQueryService.count(query);
    }

    public List<WfProcessInstance> getProcessInstancesByBusinessKey(String businessKey) {
        return persistence.findProcessInstancesByBusinessKey(businessKey);
    }

    /**
     * 改流程实例的名称 —— 列表页与通知里给人看的那句话。
     *
     * <p>与 {@code businessKey} 的分工：businessKey 是业务方的单号（对外、要做唯一性），
     * name 是事后补的一句可读描述（对内、进标题）。两者都不强制、都不唯一、可以为空，
     * 但**不能互相顶替** —— 拿单号当标题会得到一串没人看得懂的编号，
     * 而那串编号怎么显示是业务方自己的事，不该由引擎替他们决定。
     *
     * <p><b>三条规则</b>：
     * <ol>
     *   <li><b>实例不存在就报错</b>，不静默返回。改名的调用方多半是在补一个业务字段，
     *       安静地"什么都没发生"会让人以为补上了 —— 直到几小时后列表里还是空标题才发现。</li>
     *   <li><b>空串与纯空白报错</b>，清空请显式传 {@code null}。
     *       空串渲染出来是一行空白标题，而"没起名字"在库里是 null ——
     *       两者在界面上一样、语义不同，留着空串等于制造一个说不清的状态。</li>
     *   <li><b>不改 revision、不走乐观锁</b>，名字与状态机无关（理由见
     *       {@code WfPersistence#setProcessInstanceName}）。</li>
     * </ol>
     *
     * <p><b>为什么必须走独立的一条 UPDATE</b>：本引擎每次推进结束时都会把
     * {@code context} 里持有的那个实例对象 {@code saveProcessInstance} 回去
     * （那是事务收口的必经之路），而那个对象是<b>改名前取的</b>。
     * 名字一旦出现在那条部分更新的列清单里，用户改完名再点一次"通过"，
     * 名字就被引擎自己抹回 null —— 症状是"名字莫名其妙又没了"，
     * 而且只在**改完名之后又推进过流程**的那些单子上出现，越查越像偶发。
     */
    public WfProcessInstance setProcessInstanceName(String processInstanceId, String name) {
        if (processInstanceId == null || processInstanceId.trim().isEmpty()) {
            throw new WfEngineException("流程实例 ID 不能为空");
        }
        if (name != null && name.trim().isEmpty()) {
            throw new WfEngineException("流程实例名称不能是空白字符串。要清空名称请传 null，"
                    + "因为「空标题」与「没起名字」在界面上长得一样、语义却不同，"
                    + "留着空串等于造出一个说不清的状态");
        }
        String trimmed = name == null ? null : name.trim();
        if (persistence.setProcessInstanceName(processInstanceId.trim(), trimmed) == 0) {
            throw new WfEngineException("流程实例不存在: " + processInstanceId.trim()
                    + "。若它刚被 terminate 或被历史清理过，那条记录已经不在了");
        }
        return persistence.findProcessInstance(processInstanceId.trim());
    }

    /**
     * 审批轨迹。
     */
    public List<WfActivityInstance> getTrail(String processInstanceId) {
        return persistence.findActivityInstances(processInstanceId);
    }

    public List<WfExecution> getExecutions(String processInstanceId) {
        return persistence.findExecutionsByProcessInstance(processInstanceId);
    }

    /**
     * 加签评论。
     *
     * <p><b>这是唯一一个"有人明确要求留痕"的入口，所以它不静默跳过，而是抛异常</b>（第 42 轮）。
     * 引擎自己写的那些留痕（{@link #recordComment}）在低档位下安静跳过是对的 ——
     * 那些是引擎顺手留的面包屑，抛异常会让一个性能配置把流程执行搞挂。
     * 但这里是调用方主动说"把这句话记下来"，回一句"好的"然后什么都没写，
     * 属于本仓第一条纪律（永远不静默降级）里最该拒绝的那一类。
     */
    public WfComment addComment(String processInstanceId, String taskId, String userId,
                                String type, String content) {
        if (!historyLevel.recordsComments()) {
            throw new WfEngineException("当前历史级别是 " + historyLevel.name().toLowerCase()
                    + "，" + historyLevel.describe() + "，因此无法记录这条评论。"
                    + "需要它就别关历史（z.wf.history-level 至少设为 audit）——"
                    + "宁可让这次调用失败，也不能回一句成功却什么都没留下");
        }
        WfComment comment = new WfComment(idGenerator.nextCommentId(), processInstanceId, userId,
                type, content);
        comment.setTaskId(taskId);
        persistence.saveComment(comment);
        return comment;
    }

    /**
     * 引擎留痕的统一入口（第 42 轮）。
     *
     * <p>收敛成一个方法不是为了少写几行，是为了**让「历史级别」这件事只有一个开关**。
     * 分散在十几个调用点各判一次的症状是：某天新加了一处留痕忘了判，
     * 于是 {@code z.wf.history-level=none} 宣称不记历史、实际还记了一半 ——
     * 而没有一条报错，只是库表比预期大（那个方向不显眼），
     * 反过来（该记的没记）才会被人发现。
     *
     * <p>与 {@link #addComment} 的差别是<b>跳过 vs 抛异常</b>，理由见那边。
     */
    private void recordComment(String processInstanceId, String operatorId,
                               String type, String content) {
        if (!historyLevel.recordsComments()) {
            return;
        }
        persistence.saveComment(new WfComment(idGenerator.nextCommentId(),
                processInstanceId, operatorId, type, content));
    }

    public List<WfComment> getComments(String processInstanceId) {
        return persistence.findComments(processInstanceId);
    }

    // ==================== 消息与信号 ====================

    /**
     * 触发一个等待中的<b>接收任务</b>（点对点）。
     *
     * <p>这是 {@code receiveTask} 唯一的正常唤醒路径。任务停在
     * {@link WfTask.Status#CREATED}、token 停在该节点，直到这里按
     * {@link com.zifang.z.wf.core.definition.WfNode#getMessageName()} 匹配上。
     *
     * <p><b>匹配到多于一个时直接报错，不挑一个执行。</b> 消息的语义是"点对点"，
     * 多个任务同时等同一个消息名说明流程定义或消息名分配有歧义；
     * 此时按 id 排序取第一个看起来很合理，实际后果是"另一条流程永远等不到"，
     * 而且没有任何报错。宁可让调用方把消息名改具体，或改用
     * {@link #broadcastSignal} 明确表达"就是要广播"。
     *
     * @param messageName 消息名，对应 receiveTask 的 {@code messageName}
     * @param processInstanceId 限定在某个流程实例内；{@code null} 表示全局查找
     * @return 被触发的流程实例
     * @throws WfEngineException 没有匹配任务，或匹配到多个
     */
    public WfProcessInstance triggerMessage(String messageName, String processInstanceId,
                                            String userId, Map<String, Object> variables,
                                            String comment) {
        // 事件网关分支优先于消息边界：两者都是"等一条消息"，但网关分支的等待
        // 是<b>竞速</b>（其余分支同时作废），边界的等待是<b>打断</b>。
        // 谁先判谁就决定了同名事件落到哪种语义上，所以放在最前面并说清楚顺序。
        WfProcessInstance raced = fireEventGatewayBranches(WfJobType.EVENT_MESSAGE, messageName,
                processInstanceId, userId, comment);
        if (raced != null) {
            return raced;
        }
        // 消息边界优先：它会打断在办的流程，而 receiveTask 是"等这条消息来"。
        // 两者同名时先看有没有订阅 —— 有订阅说明作者写的是打断语义。
        WfProcessInstance interrupted = fireSubscriptions(WfJobType.MESSAGE, messageName,
                processInstanceId, userId, comment);
        if (interrupted != null) {
            return interrupted;
        }
        List<WfTask> matched = findWaitingReceiveTasks(messageName, processInstanceId);
        if (matched.isEmpty()) {
            throw new WfEngineException("没有等待消息 [" + messageName + "] 的接收任务"
                    + (processInstanceId == null ? "" : "（流程实例 " + processInstanceId + "）"));
        }
        if (matched.size() > 1) {
            List<String> ids = new ArrayList<>();
            for (WfTask task : matched) {
                ids.add(task.getId() + "@" + task.getProcessInstanceId());
            }
            throw new WfEngineException("消息 [" + messageName + "] 匹配到 " + matched.size()
                    + " 个接收任务，点对点消息无法决定触发哪一个: " + ids
                    + "。请把消息名改得更具体，或改用 broadcastSignal 表达广播语义");
        }
        return completeTask(matched.get(0).getId(), userId, comment, variables);
    }

    /**
     * 候选：一条"正在等某条消息"的执行点。
     *
     * <p>三类等待形态在数据上长得完全不一样（事件网关分支与消息边界是 job，
     * 接收任务是 task），但对"这条消息该唤醒谁"这个问题来说，
     * 它们只需要回答同样的三件事：属于哪条流程实例、是哪一条等待记录、
     * 以及用来做执行级变量匹配的 executionId。
     * 把它们统一成这一层，是为了让 {@link #correlate} 与 {@link #triggerMessage}
     * <b>共用同一份候选定义</b> —— 两者的差别只该是"多几个筛选条件"，
     * 候选集本身一旦分叉，"correlate 找不到但 triggerMessage 能触发"就是 bug。
     */
    private static final class MessageCandidate {

        /** 等待形态，出现在歧义报错的诊断里。 */
        private final String kind;

        private final String processInstanceId;

        /** job id 或 task id —— 报错要能点名到具体哪一条，不能只说"匹配到 2 个"。 */
        private final String targetId;

        /** 执行级变量匹配用；接收任务可能没有。 */
        private final String executionId;

        private final WfJob job;

        private final WfTask task;

        private MessageCandidate(String kind, String processInstanceId, String targetId,
                                 String executionId, WfJob job, WfTask task) {
            this.kind = kind;
            this.processInstanceId = processInstanceId;
            this.targetId = targetId;
            this.executionId = executionId;
            this.job = job;
            this.task = task;
        }

        @Override
        public String toString() {
            return kind + "(" + processInstanceId + "/" + targetId + ")";
        }
    }

    /**
     * 消息关联：<b>不给出流程实例 id，由引擎自己找到那条该被唤醒的流程</b>。
     *
     * <p>对应 Camunda 的 {@code RuntimeService#createMessageCorrelation(...).correlate()}。
     * 与 {@link #triggerMessage} 的差别只有一个：候选集要多过几道筛选。
     * 候选集本身来自同一份定义，所以两者的行为只在"找不到目标"时才分岔 ——
     * {@code triggerMessage} 要求调用方给出 id，{@code correlate} 替它找。
     *
     * <p><b>零条与多条都报错，且分开说</b>：零条时把"有多少条被条件筛掉了"一并报出来
     * —— 「没有任何流程在等这条消息」与「有 3 条在等，但业务键对不上」是两种完全不同的
     * 故障，合并成一句"没找到"会让排查从零开始。
     * 多条时列出每条候选的形态与 id：点对点消息必须能决定触发哪一个，
     * 随机挑一条等于把一条消息投给了错误的单，而这类错误事后极难发现。
     *
     * <p><b>刻意不做 {@code correlateAll}</b>：唤醒全部的语义已由
     * {@link #broadcastSignal} 覆盖，两套并行的「唤醒全部」只会让调用方
     * 不知道该用哪个，而它们的差别（一个点名消息一个广播信号）
     * 本来就该在方法名上就说清楚。
     *
     * <p><b>匹配条件不产生任何副作用</b>：{@code variables} /
     * {@code localVariables} 只用来挑出那一条候选，<b>不回写流程变量</b>。
     * 两个理由，第二个是主因：
     * <ul>
     *   <li><b>三条候选路径必须一致。</b> 候选有事件网关分支、消息边界、接收任务三种，
     *       而只有接收任务那条的触发入口（{@link #completeTask}）接受变量。
     *       让"条件顺便写回去"只对三分之一的路径生效，等于同一次关联请求
     *       会因命中形态不同而产生不同的副作用 —— 调用方无法预判，
     *       也无法在只跑过其中一种形态的测试里发现。</li>
     *   <li><b>条件写错时不该顺手污染数据。</b> 匹配条件常直接来自外部消息体
     *       （ERP 回执、MQ payload），把未经校验的外部字段灌进流程状态，
     *       等于让"配错了"从一次可回滚的报错变成一次已经落库的数据损坏。
     *       真要写入，让调用方显式调 {@code WfVariableService#setVariables}。</li>
     * </ul>
     * 与 Camunda 的 {@code correlate(processVariables)} 有这一处差别，是有意为之。
     *
     * @param userId  触发人（记入评论与轨迹）
     * @param comment 触发说明
     * @return 被触发的流程实例
     * @throws WfEngineException 消息名为空、零候选、或多于一条候选
     */
    public WfProcessInstance correlate(WfMessageCorrelation criteria, String userId,
                                       String comment) {
        if (criteria == null) {
            throw new WfEngineException("关联条件不能为空");
        }
        criteria.requireMessageName();
        String messageName = criteria.getMessageName().trim();

        List<MessageCandidate> waiting = waitingCandidates(messageName,
                criteria.getProcessInstanceId());
        if (waiting.isEmpty()) {
            throw new WfEngineException("没有任何流程在等消息 [" + messageName + "]"
                    + (criteria.getProcessInstanceId() == null ? "" : "（流程实例 "
                            + criteria.getProcessInstanceId() + "）"));
        }

        List<MessageCandidate> matched = new ArrayList<>();
        for (MessageCandidate candidate : waiting) {
            if (matches(candidate, criteria)) {
                matched.add(candidate);
            }
        }
        if (matched.isEmpty()) {
            // 关键诊断：把「有 N 条在等但都没匹配上」这件事说出来，
            // 否则调用方只知道没找到，却不知道该去调条件还是该去查为什么没人在等
            throw new WfEngineException("有 " + waiting.size() + " 条流程在等消息 [" + messageName
                    + "]，但没有一条满足关联条件 " + criteria.describe()
                    + "。在等的候选: " + waiting
                    + "。变量匹配要求值完全相等（键不存在算不匹配，不等于「值为 null」）");
        }
        if (matched.size() > 1) {
            throw new WfEngineException("消息 [" + messageName + "] 匹配到 " + matched.size()
                    + " 条流程，点对点关联无法决定触发哪一条: " + matched
                    + "（条件 " + criteria.describe() + "）。"
                    + "请把条件写得更具体，或改用 broadcastSignal 表达广播语义");
        }

        MessageCandidate winner = matched.get(0);
        log.info("消息关联命中: {}，条件 {}", winner, criteria.describe());
        if (winner.task != null) {
            // 刻意<b>不</b>把匹配用的变量回写：见 correlate 方法注释里「条件不产生副作用」那段。
            return completeTask(winner.task.getId(), userId, comment, null);
        }
        if (winner.job.getType() == WfJobType.EVENT_MESSAGE) {
            fireEventGatewayBranch(winner.job, userId, "消息关联 [" + messageName + "]"
                    + (comment == null ? "" : "：" + comment));
            return requireInstance(winner.job.getProcessInstanceId());
        }
        WfProcessInstance instance = fireEventBoundary(winner.job, "消息关联 [" + messageName + "]"
                + (comment == null ? "" : "：" + comment));
        if (instance == null) {
            // fireEventBoundary 在 token 已不在宿主节点上时返回 null（按已办结处理）。
            // 关联已经选定了这一条，却没能推进 —— 必须在调用方看到 null 之前就停住，
            // 否则"关联成功"与"流程真的动了"之间会隔一个空。
            throw new WfEngineException("消息关联选中了 " + winner
                    + "，但触发时它已不满足条件（token 离开了宿主节点），未发生任何推进");
        }
        return instance;
    }

    /**
     * 一条候选是否满足关联条件。
     *
     * <p>变量的比较用 {@code Object.equals}，<b>不做类型宽松</b>：
     * {@code 1} 与 {@code "1"} 判为不等。理由是审批变量要经 JSON 往返，
     * 数字变字符串是常态，可宽松比较一旦判等，调用方就永远查不出
     * 「为什么这条消息配上了另一条单」—— 而错配一条审批单的后果远大于匹配失败。
     * 键不存在算不匹配，而不是「值为 null」：这两种情况在排障时要分开看。
     */
    private boolean matches(MessageCandidate candidate, WfMessageCorrelation criteria) {
        // 只查一次：三类条件各自查一遍的话，同一条候选最多会读三次同一行，
        // 而候选数在"消息名写得太泛"时会有几十条 —— 那正是最需要报错的场景，
        // 不该在这里先付三倍读。
        WfProcessInstance instance = null;
        if (notBlankText(criteria.getBusinessKey()) || notBlankText(criteria.getDefinitionKey())
                || !criteria.getVariables().isEmpty()) {
            instance = persistence.findProcessInstance(candidate.processInstanceId);
            if (instance == null) {
                return false;
            }
        }
        if (notBlankText(criteria.getBusinessKey())) {
            if (!criteria.getBusinessKey().trim().equals(instance.getBusinessKey())) {
                return false;
            }
        }
        if (notBlankText(criteria.getDefinitionKey())) {
            if (!criteria.getDefinitionKey().trim().equals(instance.getDefinitionKey())) {
                return false;
            }
        }
        if (!criteria.getVariables().isEmpty()) {
            if (!valuesEqual(instance.getVariables(), criteria.getVariables())) {
                return false;
            }
        }
        // 实例已查过就不再重复用上面的引用 —— 上面任一条件不满足就直接 return 了，
        // 走到这里说明 instanceLoaded 为 true 且 instance 非空。
        if (!criteria.getLocalVariables().isEmpty()) {
            if (candidate.executionId == null) {
                return false;
            }
            WfExecution execution = persistence.findExecution(candidate.executionId);
            if (execution == null
                    || !valuesEqual(execution.getVariables(), criteria.getLocalVariables())) {
                return false;
            }
        }
        return true;
    }

    private static boolean valuesEqual(Map<String, Object> actual, Map<String, Object> wanted) {
        if (actual == null) {
            return false;
        }
        for (Map.Entry<String, Object> entry : wanted.entrySet()) {
            // containsKey 与 Objects.equals 都要：
            // 少了 containsKey，条件里写 k=null 就会匹配上"根本没有 k"的流程 ——
            // 那是两种不同的状态，排障时必须分开看；
            // 少了 Objects.equals（直接 entry.getValue().equals(...)），
            // 条件里写 k=null 会在匹配前先抛 NPE，把"条件写错"报成"引擎内部错误"。
            if (!actual.containsKey(entry.getKey())
                    || !Objects.equals(entry.getValue(), actual.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private static boolean notBlankText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 收集全部"正在等这条消息"的候选。
     *
     * <p>三类等待形态按 {@link #triggerMessage} 里的同一顺序列出
     * （事件网关分支 → 消息边界 → 接收任务），不是为了"优先触发某个"，
     * 而是为了<b>歧义时报错的顺序稳定</b>：同一条消息同时被边界与接收任务等着的
     * 情况很少，但一旦发生，报错里那几行的先后不该取决于 map 的迭代顺序。
     */
    private List<MessageCandidate> waitingCandidates(String messageName, String processInstanceId) {
        List<MessageCandidate> candidates = new ArrayList<>();
        WfJobQuery query = new WfJobQuery().setPageNum(1).setPageSize(500);
        if (processInstanceId != null) {
            query.setProcessInstanceId(processInstanceId);
        }
        for (WfJob job : persistence.queryJobs(query.setType(WfJobType.EVENT_MESSAGE))) {
            if (messageName.equals(job.getSubscriptionName())) {
                candidates.add(new MessageCandidate("事件网关分支", job.getProcessInstanceId(),
                        job.getId(), job.getExecutionId(), job, null));
            }
        }
        for (WfJob job : persistence.queryJobs(new WfJobQuery().setType(WfJobType.MESSAGE)
                .setPageNum(1).setPageSize(500).setProcessInstanceId(processInstanceId))) {
            if (messageName.equals(job.getSubscriptionName())) {
                candidates.add(new MessageCandidate("消息边界", job.getProcessInstanceId(),
                        job.getId(), job.getExecutionId(), job, null));
            }
        }
        for (WfTask task : findWaitingReceiveTasks(messageName, processInstanceId)) {
            candidates.add(new MessageCandidate("接收任务", task.getProcessInstanceId(),
                    task.getId(), task.getExecutionId(), null, task));
        }
        return candidates;
    }

    /**
     * 广播一个信号，唤醒<b>全部</b>等待该信号名的接收任务。
     *
     * <p>与 {@link #triggerMessage} 的区别就是信号与消息的区别：
     * 消息点对点、只唤醒一个；信号广播、唤醒所有订阅者。
     * 提供两个方法而不是给 {@code triggerMessage} 加一个 boolean 开关，
     * 是为了让"我以为我唤醒了一个"这种误用在编译期就暴露。
     *
     * @return 被触发的流程实例（按任务创建顺序）
     * @throws WfEngineException 一个都没匹配到 —— 静默返回空列表会让"消息名写错了"
     *         这类问题一直潜伏到某天没人再等这条消息为止
     */
    public List<WfProcessInstance> broadcastSignal(String signalName, String userId,
                                                   Map<String, Object> variables, String comment) {
        // 信号可以命中多个实例上的多个分支，每一个都要各自走一次竞速
        List<WfProcessInstance> advanced = new ArrayList<>();
        WfProcessInstance raced = fireEventGatewayBranches(WfJobType.EVENT_SIGNAL,
                signalName, null, userId, comment);
        if (raced != null) {
            advanced.add(raced);
        }
        // 信号边界订阅也算订阅者：广播的语义本来就是"叫醒所有在听的"
        List<WfProcessInstance> interrupted = fireAllSubscriptions(WfJobType.SIGNAL,
                signalName, userId, comment);
        List<WfTask> matched = findWaitingReceiveTasks(signalName, null);
        if (matched.isEmpty() && interrupted.isEmpty() && advanced.isEmpty()) {
            throw new WfEngineException("没有等待信号 [" + signalName + "] 的接收任务、信号订阅"
                    + "或事件网关分支");
        }
        // 三路收集的实例都要进返回值。漏掉任何一路的后果是"事情做了但调用方看不见"：
        // 边界订阅那一路曾经只推进不返回，于是广播一次信号后调用方拿到空列表，
        // 以为没人订阅，而流程其实已经被打断了。
        for (WfProcessInstance each : interrupted) {
            advanced.add(each);
        }
        for (WfTask task : matched) {
            advanced.add(completeTask(task.getId(), userId, comment, variables));
        }
        log.info("广播信号 [{}] 唤醒 {} 个事件网关分支，触发 {} 个信号订阅，唤醒 {} 个接收任务",
                signalName, raced == null ? 0 : 1, interrupted.size(), matched.size());
        return advanced;
    }

    /**
     * 消费一条消息/信号边界订阅。
     *
     * <p>与 {@code receiveTask} 的区别是<b>打断</b>：宿主节点上的待办作废、
     * token 被拉到边界事件上走补偿分支。典型用途是"撤销申请""加急插队"。
     *
     * @return 被触发的流程实例；没有匹配订阅时返回 {@code null}
     */
    private WfProcessInstance fireSubscriptions(WfJobType type, String eventName,
                                                String processInstanceId, String userId,
                                                String comment) {
        List<WfProcessInstance> fired = fireAllSubscriptions(type, eventName, userId, comment,
                processInstanceId);
        if (fired.isEmpty()) {
            return null;
        }
        if (fired.size() > 1) {
            // 点对点消息必须能决定触发哪一个。匹配到多个说明作者该用信号（广播），
            // 与 receiveTask 那边同一个理由：宁可报错也别随机挑一个
            List<String> ids = new ArrayList<>();
            for (WfProcessInstance instance : fired) {
                ids.add(instance.getId());
            }
            throw new WfEngineException(type.getLabel() + " [" + eventName + "] 匹配到 "
                    + fired.size() + " 个订阅实例，点对点触发无法决定是哪一个: " + ids
                    + "。请把名字改得更具体，或改用 broadcastSignal 表达广播语义");
        }
        return fired.get(0);
    }

    private List<WfProcessInstance> fireAllSubscriptions(WfJobType type, String eventName,
                                                         String userId, String comment) {
        return fireAllSubscriptions(type, eventName, userId, comment, null);
    }

    /**
     * 消费全部匹配订阅。
     *
     * <p>订阅的名字存在 job 的 {@code subscriptionName} 字段里，不是 {@code exceptionMessage}
     * （后者要和"失败原因"共用，而排障视图需要同时看到这两个值，见 {@code WfJob#subscriptionName}）。
     * 名字没有独立成列所以 SQL 查不出来，只能按类型捞回来在内存里比对；
     * 订阅的量级是"在办的单数"，审批系统里通常只有同时在办的那几十上百条，够用。
     *
     * <p>本方法<b>不按 duedate 过滤</b>：三条订阅路径（{@link #MESSAGE} / {@link #SIGNAL} /
     * {@link WfJobType#ESCALATION}）建 job 时 duedate 一律为 null，"已到期"不是它们的状态。
     * 真正的到期触发走定时器扫描器那条路（{@link #TIMER}），两条路不共用 job 类型 ——
     * 共用的话这里就必须开始判 duedate，而那是 {@link WfJobType#EVENT_TIMER} 里记过的坑。
     */
    private List<WfProcessInstance> fireAllSubscriptions(WfJobType type, String eventName,
                                                         String userId, String comment,
                                                         String processInstanceId) {
        List<WfProcessInstance> advanced = new ArrayList<>();
        if (eventName == null || eventName.trim().isEmpty()) {
            throw new WfEngineException(type.getLabel() + "名不能为空");
        }
        String wanted = eventName.trim();
        WfJobQuery query = new WfJobQuery().setType(type);
        if (processInstanceId != null) {
            query.setProcessInstanceId(processInstanceId);
        }
        for (WfJob job : persistence.queryJobs(query.setPageNum(1).setPageSize(500))) {
            if (!wanted.equals(job.getSubscriptionName())) {
                continue;
            }
            // 先删再触发：并发触发器抢同一条订阅时，
            // 后到的那个会看到任务不在宿主节点上而安全跳过，而不是把补偿分支走两遍
            persistence.deleteJob(job.getId());
            String reason = type.outcomePrefix() + type.getLabel() + " [" + wanted + "]"
                    + (comment == null ? "" : "：" + comment);
            WfProcessInstance instance = null;
            if (type == WfJobType.ESCALATION) {
                WfProcessInstance probe = persistence.findProcessInstance(job.getProcessInstanceId());
                WfNode escalationNode = probe == null || probe.getStatus() == null
                        || probe.getStatus().isTerminal() ? null
                        : definitionOf(probe).node(job.getElementId());
                if (escalationNode != null
                        && escalationNode.getType() == WfNodeType.INTERMEDIATE_CATCH_EVENT) {
                    try {
                        if (fireEventGatewayBranch(job, userId, reason)) {
                            instance = requireInstance(job.getProcessInstanceId());
                        }
                    } catch (WfConditionalEventBlockedException blocked) {
                        log.info("升级捕获事件 {} 条件不成立，跳过本次触发：{}",
                                escalationNode.getId(), blocked.getMessage());
                    }
                } else {
                    instance = fireEventBoundary(job, reason);
                }
            } else {
                instance = fireEventBoundary(job, reason);
            }
            if (instance != null) {
                advanced.add(instance);
            }
        }
        if (!advanced.isEmpty()) {
            log.info("{} [{}] 触发 {} 个边界订阅", type.getLabel(), wanted, advanced.size());
        }
        return advanced;
    }

    /**
     * 找出等待指定消息/信号的接收任务。
     *
     * <p>必须按 {@code type=receiveTask} 过滤，不能只按 category 匹配：
     * {@code WfReceiveTaskBehavior} 是把 messageName 写进 {@code category} 的，
     * 而 {@code category} 本身是通用字段，人工任务、审批分组都会用它。
     * 只按 category 查会把一批普通人工任务一起"唤醒"，而它们其实在等人。
     */
    private List<WfTask> findWaitingReceiveTasks(String messageName, String processInstanceId) {
        if (messageName == null || messageName.trim().isEmpty()) {
            throw new WfEngineException("消息名不能为空");
        }
        WfTaskQuery query = new WfTaskQuery()
                .setCategory(messageName)
                .setOpenOnly(true)
                .setPageNum(1)
                .setPageSize(Integer.MAX_VALUE);
        if (processInstanceId != null) {
            query.setProcessInstanceId(processInstanceId);
        }
        List<WfTask> found = persistence.queryTasks(query);
        if (found == null || found.isEmpty()) {
            return new ArrayList<>();
        }
        List<WfTask> matched = new ArrayList<>();
        for (WfTask task : found) {
            if (task != null
                    && com.zifang.z.wf.core.definition.WfNodeType.RECEIVE_TASK
                            .bpmnName().equals(task.getType())) {
                matched.add(task);
            }
        }
        return matched;
    }

    /**
     * 记一条"该活动完成"的历史。
     *
     * <p><b>只在两条路径上调用</b>：会签未收口（那一步不走 leave），
     * 以及没有 token 可推进的兜底。正常路径由 {@code WfEngine#leave} 统一写，
     * 两边都写会让同一步骤在轨迹上出现两条。
     *
     * <p>{@code execution} <b>真的会是 null</b>：兜底那条路径的整个存在意义就是
     * 「任务有 executionId、但那条 token 查不到了」。此前这里无条件
     * {@code execution.getId()}，于是那条兜底路径一进去就 NPE ——
     * 而它要记的恰恰是「任务已完成但没有 token 可推进」这件事，
     * NPE 把这条事实连同 {@code completeTask} 的返回值一起吃掉了，
     * 现象是"任务已经 COMPLETED 了，调用方却拿到一个异常"。
     */
    private void recordActivityComplete(WfProcessInstance instance, WfDefinition definition,
                                        WfTask task, WfExecution execution, String userId,
                                        String comment) {
        if (!historyLevel.recordsActivityHistory()) {
            return;
        }
        if (definition.node(task.getDefinitionId()) == null) {
            return;
        }
        WfActivityInstance history = new WfActivityInstance();
        history.setId(idGenerator.nextActivityId());
        history.setProcessInstanceId(instance.getId());
        history.setProcessDefinitionKey(instance.getDefinitionKey());
        history.setActivityId(task.getDefinitionId());
        history.setActivityName(task.getName());
        history.setActivityType(task.getType());
        // 兜底路径上退回任务自己记的那个 id：它可能已经查不到对应的行了，
        // 但「当时指向哪里」是这条历史唯一还有价值的信息，不能因为查不到就丢掉
        history.setExecutionId(execution == null
                ? task.getExecutionId() : execution.getId());
        history.setAssignee(userId);
        history.setStartTime(task.getCreateTime());
        history.setEndTime(new Date());
        history.setDurationMillis(task.getCreateTime() == null ? 0L
                : System.currentTimeMillis() - task.getCreateTime().getTime());
        history.setOutcome(comment != null && !comment.isEmpty() ? comment : "completed");
        persistence.saveActivityInstance(history);
    }

    // ==================== 多实例（会签 / 或签） ====================

    private boolean isMultiInstance(WfDefinition definition, String nodeId) {
        WfNode node = nodeId == null ? null : definition.node(nodeId);
        return node != null && node.isMultiInstance();
    }

    /**
     * 会签是否收口；收口时作废剩余实例、结束兄弟 token。
     *
     * <p>收口后<b>只让当前这条 token 往下走</b>，其余 token 直接结束 ——
     * 它们停在同一个节点上，而流程只能有一个 token 离开该节点，
     * 否则每收口一次就多出一条并行的后续路径。
     *
     * <p>剩余实例的任务被置为 {@code CANCELLED} 而不是删掉：
     * 已下发出去的待办要从办理人的列表里消失，但"曾经有过这个会签实例"
     * 是审计要问的事，删了就答不上来了。
     *
     * <p><b>{@code current} 必须传调用方手里那个对象，不能只传 id 再读一遍</b>：
     * {@code findExecution} 返回的是<b>副本</b>。重新读一次会让同一次推进里
     * 出现两个不同的 execution 对象，而落库写的是调用方那一个 ——
     * 于是串行推进时写在副本上的 {@code loopCounter} 会被丢掉，
     * 每一轮都读到 0、每轮都建第 1 个实例。症状是"三个人都办了一遍 alice"。
     *
     * @param current 当前这条 token（<b>传对象而不是 id</b>，见上）
     * @return true = 已收口，流程可以继续往下；false = 还要继续等
     */
    private boolean closeMultiInstanceIfDone(WfContext context, WfProcessInstance instance,
                                             WfDefinition definition, String nodeId,
                                             WfExecution current) {
        WfNode node = definition.node(nodeId);
        List<WfTask> nodeTasks = persistence.queryTasks(new WfTaskQuery()
                .setProcessInstanceId(instance.getId())
                .setDefinitionId(nodeId)
                .setPageNum(1).setPageSize(Integer.MAX_VALUE));
        int loopCounter = loopCounterOf(current);

        // 串行与并行的完成判定是**两件事**，不能共用：串行下"办结了一个实例"
        // 之后本来就该再办一个，此刻库里的在办任务数是 0，
        // 而并行的判定恰恰是"在办为 0 就收口" —— 套过去会办完第一个就往下走
        if (node.isSequential()) {
            return closeSequentialIfDone(context, instance, node, nodeTasks,
                    current, loopCounter);
        }

        WfMultiInstance.Stats stats = WfMultiInstance.stats(nodeTasks);
        Map<String, Object> loopVars = WfMultiInstance.loopVariables(
                instance.getVariables(), stats, loopCounter);
        boolean done = WfMultiInstance.isComplete(node.getCompletionCondition(),
                engine.getExpressionEvaluator(), stats, loopVars);

        WfMultiInstance.publishStats(context, stats);
        log.info("会签进度 {} -> {}", WfMultiInstance.describe(node, stats), done ? "收口" : "继续等待");

        if (!done) {
            return false;
        }
        return closeMultiInstanceNow(context, instance, node, nodeTasks,
                current == null ? null : current.getId());
    }

    /**
     * 串行多实例：办结一个实例之后，是该建下一个还是收口。
     *
     * <p>判定的依据是<b>冻在 token 上的计划数</b>（{@link WfMultiInstance#PLANNED_TOTAL}），
     * 不是库里的任务数：串行下同一时刻只有一条任务，办结的那条还没被下一条取代，
     * 数任务永远得到"在办 0、已办 1"，照并行那套判就会第一个办完就往下走。
     *
     * <p>完成条件仍然照常生效（{@code ${nrOfCompletedInstances >= 2}} 这类或签/计数会签），
     * 它在"下一个实例建出来之前"求值 —— 与 Camunda 一致：
     * 决定要不要继续的是"上一个实例办完之后"的局面。
     */
    private boolean closeSequentialIfDone(WfContext context, WfProcessInstance instance,
                                          WfNode node, List<WfTask> nodeTasks,
                                          WfExecution current, int loopCounter) {
        WfMultiInstance.Stats raw = WfMultiInstance.stats(nodeTasks);
        int total = plannedTotalOf(current, raw.getTotal());
        boolean conditionMet = WfMultiInstance.isCompletionConditionMet(
                node.getCompletionCondition(), engine.getExpressionEvaluator(),
                WfMultiInstance.loopVariables(instance.getVariables(), raw, loopCounter));
        boolean isLast = loopCounter + 1 >= total;

        if (conditionMet || isLast) {
            // 收口时发布的在办数就是 0：串行此刻确实没有实例在办
            WfMultiInstance.publishStats(context, WfMultiInstance.statsOf(total, 0, raw.getCompleted()));
            log.info("串行多实例 {} 第 {} 个办结（共 {} 个，完成条件 {}）-> 收口",
                    node.getId(), loopCounter, total,
                    conditionMet ? "成立" : "已是最后一个");
            return closeMultiInstanceNow(context, instance, node, nodeTasks,
                    current == null ? null : current.getId());
        }

        // 建下一个实例。建不出来时 advanceSequentialInstance 已经 fail 过了，
        // 这里返回 false 让调用方把本 token 停在本节点 —— 实例已内部终止，
        // 不会再有人来推进它，但也不会凭空往下走
        boolean advanced = engine.advanceSequentialInstance(context, node, current, loopCounter + 1);
        if (advanced) {
            // 下一个实例已经在办，发布出去的"在办"要是 1：
            // 完成条件常按 nrOfActiveInstances 判断，写 0 会让下一次求值判错
            WfMultiInstance.publishStats(context,
                    WfMultiInstance.statsOf(total, 1, raw.getCompleted()));
        }
        log.info("串行多实例 {} 第 {} 个办结（共 {} 个）-> 继续第 {} 个",
                node.getId(), loopCounter, total, loopCounter + 1);
        return false;
    }

    /**
     * 真的收口：作废剩余实例的待办、结束仍停在本节点的其他 token。
     *
     * <p>串行跑到这里时通常已经没有"剩余实例"了 —— 这段是并行那条路的主逻辑，
     * 串行复用它是为了让"收口"这件事只有一份实现（作废待办 + 结束兄弟 token
     * 各有一条容易漏的细节，比如结束 token 时必须一并把它停掉）。
     */
    private boolean closeMultiInstanceNow(WfContext context, WfProcessInstance instance,
                                          WfNode node, List<WfTask> nodeTasks,
                                          String currentExecutionId) {
        for (WfTask pending : WfMultiInstance.cancellable(nodeTasks)) {
            pending.setStatus(WfTask.Status.CANCELLED);
            pending.setEndTime(new Date());
            pending.nextRevision();
            persistence.saveTask(pending);
            hookDispatcher.fireDeleted(pending.getId(), pending.getAssignee(),
                    instance.getId(), "multi-instance-closed");
        }

        for (WfExecution token : persistence.findExecutionsByProcessInstance(instance.getId())) {
            if (token.isEnded()
                    || !node.getId().equals(token.getActivityId())
                    || (currentExecutionId != null && currentExecutionId.equals(token.getId()))) {
                continue;
            }
            token.setState(WfExecution.State.ENDED);
            persistence.saveExecution(token);
        }
        return true;
    }

    private int loopCounterOf(WfExecution token) {
        if (token == null || token.getVariables() == null) {
            return 0;
        }
        Object counter = token.getVariables().get(WfMultiInstance.LOOP_COUNTER);
        return counter instanceof Number ? ((Number) counter).intValue() : 0;
    }

    /**
     * 这条 token 上冻着的计划实例数；读不到就退回按任务数算。
     *
     * <p>读不到只可能发生在"定义里写了 isSequential 而 token 上没有这个标记"
     * （老数据、或外部直接改库造出来的 token）。这时退回按任务数算，
     * 并让它继续跑完——不是静默跳过，而是让结果由已有的数据决定，
     * 总好过因为一个标记缺失就把整条流程判成非法。
     */
    private int plannedTotalOf(WfExecution token, int fallback) {
        if (token == null || token.getVariables() == null) {
            return fallback;
        }
        Object planned = token.getVariables().get(WfMultiInstance.PLANNED_TOTAL);
        return planned instanceof Number ? ((Number) planned).intValue() : fallback;
    }

    // ==================== 错误路由（BPMN Error） ====================

    /**
     * 在指定任务所在的活动上抛出一个 BPMN 业务错误，路由到匹配的边界事件。
     *
     * <p>这是"某一步失败了不要让整条流程死掉"的入口：边界事件带一个
     * {@code errorCode}，只捕获同码的错误。没有匹配时流程以内部终止收场
     * 并记下错误码 —— 不静默继续，因为静默继续等于"这一步没做但看起来做了"。
     *
     * <p>触发边界事件时：宿主节点上<b>还没办结的待办被作废</b>
     * （不然后续流程走完了，列表里还挂着一个永远办不完的活）。
     *
     * @param taskId 出错的任务；用任务反查宿主节点与 token
     * @param errorCode 错误码，与 boundaryEvent 的 errorRef 匹配（不区分大小写）
     * @return 被触发后流程实例的最新状态
     */
    public WfProcessInstance handleBpmnError(String taskId, String errorCode,
                                             String message, Map<String, Object> variables) {
        WfTask task = requireTask(taskId);
        if (!task.isOpen()) {
            // 任务已办结/作废时它的 token 早已不在该节点上。
            // 此时再路由错误，会去找一个不属于该活动的 token，
            // 把流程从别处拽到边界事件上 —— 比不路由更糟。
            throw new WfEngineException("任务已办结或已作废（" + task.getStatus()
                    + "），不能再路由错误: " + taskId);
        }
        WfProcessInstance instance = requireInstance(task.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            throw new WfEngineException("流程实例已结束，无法再路由错误: " + instance.getId());
        }
        requireErrorCode(errorCode);
        WfDefinition definition = definitionOf(instance);
        String nodeId = task.getDefinitionId();
        WfNode boundary = findErrorBoundary(definition, nodeId, errorCode);

        // ---- 记录错误：让"为什么失败"在轨迹与日志里都能查到 ----
        recordComment(instance.getId(), errorOperator(task), "error",
                "节点 " + nodeId + " 抛出 BPMN 错误 [" + errorCode + "]: " + message);
        log.warn("流程 {} 节点 {} 抛出 BPMN 错误 [{}]: {}",
                instance.getId(), nodeId, errorCode, message);

        if (boundary == null) {
            return terminateForUncaughtError(instance, nodeId, errorCode, message,
                    "节点 " + nodeId + " 上没有匹配该错误码的边界事件");
        }

        // ---- 找 token：它必须停在宿主节点上，否则路由没有「当前执行」可言 ----
        WfExecution execution = tokenOnNode(instance, nodeId, task.getExecutionId());

        cancelOpenTasksOn(instance.getId(), nodeId);
        if (execution == null) {
            return terminateForUncaughtError(instance, nodeId, errorCode, message,
                    "没有停在节点 " + nodeId + " 上的 token，无法路由到边界事件 "
                            + boundary.getId());
        }

        // ---- 把 token 移到边界事件上，由它沿出线走补偿分支 ----
        return routeToErrorBoundary(instance, definition, boundary, execution,
                errorCode, variables);
    }

    /**
     * 错误码不能为空。
     *
     * <p>抽出来是因为<b>两个入口（任务侧与外部任务侧）都要这道闸</b>，
     * 而漏掉任何一边都会让"没填码"这件事变成一次静默的内部终止 ——
     * worker 以为报上去了，流程却直接死了，两边都没有报错。
     */
    private void requireErrorCode(String errorCode) {
        if (errorCode == null || errorCode.trim().isEmpty()) {
            throw new WfEngineException("errorCode 不能为空："
                    + "没有码就没有边界事件能捕获它，流程只能直接失败");
        }
    }

    /**
     * 找出<b>仍停在 {@code hostNodeId} 上</b>的那条 token。
     *
     * <p>优先用调用方给的那条（任务/外部任务都带着自己的 executionId），
     * 但**必须核对它真的在这个节点上**，对不上就退回全实例扫描。
     *
     * <p>核对的理由是一条真实存在的坏后果：路由错误时会把找到的那条 token
     * <b>直接搬到边界事件上</b>，而这条 token 是当前流程里唯一的"当前执行"。
     * 它若其实停在别的节点（多实例、补偿撤销后复用、别的路径抢先推进过），
     * 搬走它等于把流程从别处硬拽下来 —— 那比不路由更糟。
     * 找不到就返回 {@code null}，由调用方走「没有 token ⇒ 终止」那条路，
     * 至少失败是显式的。
     */
    private WfExecution tokenOnNode(WfProcessInstance instance, String hostNodeId,
                                    String preferredExecutionId) {
        if (hostNodeId == null) {
            return null;
        }
        if (preferredExecutionId != null) {
            WfExecution preferred = persistence.findExecution(preferredExecutionId);
            if (preferred != null && hostNodeId.equals(preferred.getActivityId())) {
                return preferred;
            }
        }
        for (WfExecution candidate
                : persistence.findExecutionsByProcessInstance(instance.getId())) {
            if (hostNodeId.equals(candidate.getActivityId())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 没有边界事件能接住这个错误 ⇒ 让流程以「内部终止」收场，并说清是哪一步、哪个码。
     *
     * <p><b>任务侧与外部任务侧共用这一段</b>（第 41 轮）。它们要回答的是同一个问题 ——
     * "这个错误没人接，流程怎么办"，答案也只能有一个：失败，并且失败得可查。
     * 各写一份的后果不是重复劳动，而是两份答案会漂 ——
     * 比如曾经有一份忘了作废待办，于是「终止」了却留着一批永远办不完的待办，
     * 从外面看和「流程卡住」没有任何区别。
     *
     * <p>因此这里<b>无条件作废本实例的全部待办</b>，包括「有边界但找不到 token」那条路。
     * 那条路原先只作废宿主节点上的待办：单 token 流程里两者等价，
     * 多实例里却会留下一批挂着的待办，而实例已经是终态了 —— 永远没人来办。
     */
    private WfProcessInstance terminateForUncaughtError(WfProcessInstance instance,
                                                        String nodeId, String errorCode,
                                                        String message, String cause) {
        instance.setStatus(WfProcessStatus.INTERNALLY_TERMINATED);
        instance.setEndTime(new Date());
        instance.setDeleteReason("BPMN 错误 [" + errorCode + "]: " + message
                + "（" + cause + "）");
        instance.nextRevision();
        persistence.saveProcessInstance(instance);
        // 待办全部作废，否则它们会永远挂在办理人列表里
        cancelOpenTasks(instance.getId());
        return instance;
    }

    /**
     * 把 token 从宿主节点搬到匹配的边界事件上，由它沿出线继续。
     *
     * <p>任务侧与外部任务侧共用（第 41 轮）：搬 token、记轨迹、起上下文、落库、
     * 收事务这一整套只有一份实现。复制一份的后果是两条路各自漂移，
     * 而症状是"任务报的错误能走补偿分支，外部任务报的不行" ——
     * 一个只看其中一条路的测试永远发现不了。
     */
    private WfProcessInstance routeToErrorBoundary(WfProcessInstance instance,
                                                  WfDefinition definition, WfNode boundary,
                                                  WfExecution token, String errorCode,
                                                  Map<String, Object> variables) {
        WfContext context = contextForError(instance, definition, token, variables);
        token.setActivityId(boundary.getId());
        token.setState(WfExecution.State.ACTIVE);
        token.setEnteredTime(new Date());
        context.recordActivity(boundary.getId(), boundary.getName(),
                boundary.getType().bpmnName(), "error:" + errorCode);
        engine.startFrom(context, token);
        persistAll(context);
        finishTransaction(context);
        log.info("流程 {} 的错误 [{}] 已路由到边界事件 {}",
                instance.getId(), errorCode, boundary.getId());
        return instance;
    }

    /**
     * 定时器 job 触发前的交叉校验：job 类型与它指向的节点类型必须对得上。
     *
     * <p><b>单独抽出来、且必须在删 job 之前调用</b>，原因是一个具体的坑：
     * {@code WfJobService#fire} 的形状是"先删 job 再推进"（并发投递时后到的那次
     * 根本查不到 job，于是同一条分支不会被走两遍）。可这道校验是<b>抛异常</b>的，
     * 抛的时候 job 已经被删了 —— 于是 {@code executeDueJobs} 的兜底
     * {@code recordFailure} 回头 {@code findJob} 只会拿到 null，
     * "执行失败"就只剩一行日志，而故障是从 job 派生的（见
     * {@code WfJobService#incidentsOf}），于是这条失败<b>在故障视图里彻底看不见</b>。
     * 一条永远等不到提醒的定时器，连报错线索都没有。
     *
     * <p>因此执行器在删之前先问一句"这条 job 到底该按哪条路走"，答不上来就
     * 当场失败、job 完好地留在原地被记成失败。
     *
     * @param job 待校验的定时器 job
     * @throws WfEngineException 类型与节点类型对不上
     */
    public void checkTimerJobDispatch(WfJob job) {
        WfProcessInstance instance = persistence.findProcessInstance(job.getProcessInstanceId());
        if (instance == null || instance.getStatus() == null || instance.getStatus().isTerminal()) {
            // 流程已终态：交给 fireTimer / fireEventBoundary 各自的早退分支去写日志与钩子。
            // 这里不拦 —— "流程结束了还有残留定时器"是清理没做干净，不是脏 job
            return;
        }
        WfNode node = definitionOf(instance).node(job.getElementId());
        if (node == null) {
            // 定义里已经没这个节点：同一条 job 早已无路可走，那两条路径各自认得出这种脏数据，
            // 不在这里替它们决定
            return;
        }
        // 先按 job 类型判 —— EVENT_* 三种是竞速，TIMER 是边界打断。
        // 节点类型只作交叉校验：两者对不上说明定义被替换过而残留了旧 job，
        // 那时报出来比"猜一个继续跑"好
        boolean race = isEventGatewayJob(job.getType());
        boolean nodeLooksRight = race
                ? node.getType() == WfNodeType.INTERMEDIATE_CATCH_EVENT
                : node.getType() == WfNodeType.BOUNDARY_EVENT;
        if (!nodeLooksRight) {
            throw new WfEngineException("job " + job.getId() + " 的类型（" + job.getType()
                    + "）与它指向的节点类型（" + node.getType() + "）对不上："
                    + "竞速型应指向 intermediateCatchEvent，打断型应指向 boundaryEvent。"
                    + "这多半是定义被替换过而残留的旧 job");
        }
    }

    /**
     * 记一条「job 被手动提前触发」的留痕。
     *
     * <p><b>为什么必须单独记一条</b>：{@link #fireTimer} 写下的原因是
     * 「timer:节点 X 停留超时（已等 N 分钟）」，而提前触发时这句话是<b>假的</b> ——
     * 它确实是被触发了，但不是因为超时。事后从轨迹上看到"停留超时"，
     * 排查的人会顺着"为什么提前超时了"找半天，而真因（有人手动点的）只在他脑子里。
     *
     * <p>所以这里只<b>追加</b>一条，不去改 {@code fireTimer} 的 reason：
     * 那条 reason 是活动轨迹的 outcome 字段，被网关与执行器读着，
     * 为了让"提前触发"这两个字塞进去而给它加参数，会牵动所有调用方。
     *
     * @param job 被触发的那条
     * @param userId 谁点的（空则记成 system）
     */
    public void recordManualJobTrigger(WfJob job, String userId) {
        if (job == null || job.getProcessInstanceId() == null) {
            return;
        }
        String due = job.getDuedate() == null ? "无到期时刻（订阅型）"
                : java.time.LocalDateTime.ofInstant(job.getDuedate().toInstant(),
                        java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter
                        .ofPattern("yyyy-MM-dd HH:mm"));
        recordComment(job.getProcessInstanceId(),
                userId == null || userId.trim().isEmpty() ? "system" : userId.trim(),
                "job",
                "job " + job.getId() + "（" + job.getType().getLabel() + "，节点 "
                        + job.getAttachedToRef() + "）被手动提前触发，原定到期时刻 " + due
                        + "。轨迹上那条「停留超时」是定时器的措辞，不适用于本次触发");
        log.info("job {} 被 {} 手动提前触发（原定到期 {}）",
                job.getId(), userId, due);
    }

    /**
     * 触发一个到期的定时器 job。
     *
     * <p><b>按 job 类型分派</b>，而不是按 {@code elementId} 解析出的节点类型
     * 或 {@code attachedToRef} 是否为空：
     * <ul>
     *   <li><b>{@code EVENT_TIMER}（事件网关的定时器分支）</b>：
     *       {@code elementId} 指向那个 intermediateCatchEvent，它<b>没有宿主</b>
     *       （它自己就是那一格）。语义是<b>竞速</b>：到点即算它赢了，其余分支作废。</li>
     *   <li><b>{@code TIMER}（边界事件的定时器）</b>：{@code elementId} 指向 boundaryEvent，
     *       {@code attachedToRef} 指向被挂的宿主。语义是<b>打断</b>：
     *       宿主上的待办作废、token 拉到边界事件上走补偿分支。</li>
     * </ul>
     *
     * <p>两者<b>刻意用不同的 job 类型</b>，而不是共用 {@code TIMER} 再靠节点类型区分：
     * 共用会让"哪些是竞速型 job"变成一处需要按节点类型反推的判断 ——
     * 而落选分支的清理（{@link #deleteCatchJobsOf}）正是按类型白名单删的，
     * 一旦漏掉一种，症状是"那条分支输掉了但它的 job 还挂着"，
     * 到点时它会去触发一条已经不在那一格上的 token，把流程静默地多推一遍。
     *
     * <p>节点类型只留作<b>交叉校验</b>（{@link #checkTimerJobDispatch}）：
     * 两者对不上说明定义被替换过而残留了旧 job，那时报出来比"猜一个继续跑"好。
     *
     * @param job 已到期的 job（调用方保证它已被删除，不会重复触发）
     * @return 是否真的触发了
     */
    public boolean fireTimer(WfJob job) {
        // 这里也校验一次而不是只靠执行器：直接调本方法的调用方（如消息边界那条续跑路径）
        // 同样要拿到这道闸门。checkTimerJobDispatch 是纯读，重复调用没有代价
        checkTimerJobDispatch(job);
        WfProcessInstance instance = persistence.findProcessInstance(job.getProcessInstanceId());
        WfNode node = instance == null || instance.getStatus() == null
                || instance.getStatus().isTerminal() ? null
                : definitionOf(instance).node(job.getElementId());
        if (node == null) {
            // 流程已终态、或定义里已经没有这个节点：交给下面两条路径各自的早退分支，
            // 它们会把"为什么没触发"写进日志与钩子，而不是让这里猜
            return fireTimerBoundary(job);
        }
        if (isEventGatewayJob(job.getType())) {
            try {
                return fireEventGatewayBranch(job, "system", "timer:事件网关分支 " + node.getId()
                        + " 的定时器到点（已等 " + WfTimerSupport.describeDuration(
                        System.currentTimeMillis() - (job.getCreateTime() == null
                                ? System.currentTimeMillis() : job.getCreateTime().getTime()))
                        + "）");
            } catch (WfConditionalEventBlockedException blocked) {
                // 定时器**静默跳过**，不往上抛：它是引擎自己在跑，
                // 条件不成立就是「这次到点不算数」，那完全正常。
                // 抛出去会让一个正常到点的定时器 job 变成失败并重试，
                // 而它永远不会成功 —— 重试耗尽后还会被记成一条故障，
                // 于是「条件不满足」变成了「流程出故障」，两件不相干的事。
                // 留痕由 conditionAllowsThisEvent 写（评论里写着条件原文）。
                log.info("事件网关分支 {} 的定时器到点但条件不成立，跳过：{}",
                        node.getId(), blocked.getMessage());
                return false;
            }
        }
        return fireTimerBoundary(job);
    }

    /**
     * 触发定时器边界事件 —— 由 {@link WfJobService} 在 job 到期时调用。
     *
     * <p>形状与 {@link #handleBpmnError} 一致：把 token 从宿主节点挪到边界事件上，
     * 由它沿出线走补偿/升级分支。差别只在"为什么挪"：
     * 错误边界是人或委托抛错触发的，定时器边界是时间到了触发的。
     *
     * @param job 已到期的 job（调用方保证它已被删除，不会重复触发）
     * @return 是否真的触发了边界事件
     */
    public boolean fireTimerBoundary(WfJob job) {
        long waitedMillis = System.currentTimeMillis()
                - (job.getCreateTime() == null ? System.currentTimeMillis()
                : job.getCreateTime().getTime());
        return fireEventBoundary(job, "timer:节点 " + job.getAttachedToRef() + " 停留超时（已等 "
                + WfTimerSupport.describeDuration(waitedMillis) + "）") != null;
    }

    /**
     * 这一格的条件式事件，这次事件到达时条件是否为真。
     *
     * <p><b>没有 {@code conditionalEventDefinition} 就恒为真</b> ——
     * 绝大多数捕获事件不写条件，走的是普通路径。
     *
     * <p><b>求值点在「事件到达这一刻」，不在建订阅的时候。</b>
     * 这一条是条件式事件全部价值所在：审批金额、当前审批人、已过天数
     * 往往都是**等待期间**才定下来的，
     * 建订阅时求值等于用还没发生的事实决定分支 ——
     * 而症状是「金额明明超了却不提醒」，且流程图上看不出任何异常。
     *
     * <p>用 {@link WfContext#getVariable} 取值而不是直接读实例变量表：
     * 并行分支上每条 token 各有局部变量（会签人的集合、该分支的当前审批人），
     * 条件引用它们时应当看到<b>这一条</b>的，而不是流程级的那一份。
     *
     * <p>条件为假时<b>留痕</b>：写一条评论说明"条件不满足、这次不算它赢"。
     * 留痕是"不静默"的兑现方式 —— 排障的人看到「提醒没来」时，
     * 需要能从轨迹上直接读出「条件当时是假的」，
     * 而不是自己再去猜那个变量当时是多少。
     */
    /** 这一格的条件原文；没写 {@code conditionalEventDefinition} 返回 {@code null}。 */
    private String conditionOf(WfNode catchEvent) {
        Object raw = catchEvent == null ? null : catchEvent.getProperties()
                .get(com.zifang.z.wf.core.definition.WfXmlParser.PROPERTY_EVENT_CONDITION);
        return raw == null ? null : String.valueOf(raw);
    }

    private boolean conditionAllowsThisEvent(WfContext context, WfNode catchEvent, String reason) {
        String condition = conditionOf(catchEvent);
        if (condition == null) {
            return true;
        }
        java.util.Map<String, Object> variables = new java.util.HashMap<>();
        WfProcessInstance instance = context.getProcessInstance();
        if (instance != null && instance.getVariables() != null) {
            variables.putAll(instance.getVariables());
        }
        WfExecution token = context.getCurrentExecution();
        if (token != null && token.getVariables() != null) {
            variables.putAll(token.getVariables());
        }
        boolean allows = evaluateEventCondition(condition, variables);
        if (!allows) {
            recordComment(instance == null ? null : instance.getId(), "system", "job",
                    "事件网关分支 " + catchEvent.getId() + " 的条件不成立（"
                            + condition + "），本次事件不算它赢，继续等待。"
                            + "触发来源：" + reason);
            log.info("流程 {} 事件网关分支 {}：条件 [{}] 不成立，本次不算它赢",
                    instance == null ? "?" : instance.getId(), catchEvent.getId(), condition);
        }
        return allows;
    }

    /**
     * 求事件条件的值。
     *
     * <p><b>求值异常判为「条件不成立」而不是「放行」</b>：
     * 条件写错（变量名拼错、语法错）时放行，等于把一条本该继续等的分支
     * 提前推进去了 —— 而流程就此走错，且没有任何报错。
     * 反过来判为不成立只是"这次不算它赢"，流程还停在那儿等人处理，
     * 症状是「提醒没来」，而后一条至少有迹可循（轨迹上写着条件不成立）。
     *
     * <p>用 {@code evaluateStrict} 而不是 {@code evaluate}：后者的 {@code failOpen}
     * 是全局配置，而这里的不放行是**这条分支自己的性质**，
     * 不该被宿主应用的配置改掉。
     */
    private boolean evaluateEventCondition(String condition,
                                           java.util.Map<String, Object> variables) {
        try {
            return engine.getExpressionEvaluator().evaluateStrict(condition, variables);
        } catch (RuntimeException e) {
            log.warn("事件条件求值失败，判为不成立: [{}] / {}", condition, e.getMessage());
            return false;
        }
    }

    /**
     * 触发任意边界事件（定时器 / 消息 / 信号）。
     *
     * <p>三种边界的<b>打断语义完全一样</b>：宿主上的待办作废、token 拉到边界事件上
     * 走补偿分支。差别只在"什么时刻触发"，所以合并成一个方法，
     * 免得三份实现各修一次、只修到两处。
     *
     * @param reason 写进评论与轨迹的原因，要能让人事后看懂这次为什么被打断
     * @return 是否真的触发了
     */
    public WfProcessInstance fireEventBoundary(WfJob job, String reason) {
        WfProcessInstance instance = requireInstance(job.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            // 流程已经结束了还在响：多半是残留 job（实例被外部直接改库终止、
            // 或清理逻辑漏了）。返回 false 而不是抛异常 ——
            // 抛出去会被执行器算成失败并重试，而重试永远不会有用。
            // 传 null 定义：流程已终态，定义可能已被删除（definitionOf 会抛），
            // 而这个分支的全部意义就是"别抛"。钩子拿不到 definitionKey 是这次早退的必然。
            fireJobExecuted(null, instance.getId(), job, false);
            log.warn("流程 {} 已是终态 {}，却还有 job {} 到期，忽略触发",
                    instance.getId(), instance.getStatus(), job.getId());
            return null;
        }
        WfDefinition definition = definitionOf(instance);
        WfNode boundary = WfJobService.resolveBoundary(definition, job);

        // 找 token：它必须仍停在宿主节点上。
        // token 早就走了还触发，等于把流程从别处拽到边界事件上 ——
        // 比如人已经办完、token 已进入下一节点，只是 job 撤得慢了一步。
        WfExecution execution = job.getExecutionId() != null
                ? persistence.findExecution(job.getExecutionId()) : null;
        WfNode hostNode = definition.node(job.getAttachedToRef());
        boolean inlineContainerHost = hostNode != null && definition.isInlineSubProcess(hostNode);
        boolean onHost = execution != null && !execution.isEnded()
                && job.getAttachedToRef().equals(execution.getActivityId());
        boolean insideContainer = execution != null && !execution.isEnded()
                && inlineContainerHost && isActivityWithinInlineContainer(
                        definition, execution.getActivityId(), hostNode.getId());
        if (execution == null || execution.isEnded() || (!onHost && !insideContainer)) {
            fireJobExecuted(definition, instance.getId(), job, false);
            log.info("job {} 触发时 token 已不在宿主节点 {} 上（当前 {}），"
                            + "按已办结处理，不触发边界事件",
                    job.getId(), job.getAttachedToRef(),
                    execution == null ? "不存在" : execution.getActivityId());
            return null;
        }

        recordComment(instance.getId(), "system", "job",
                reason + "，触发边界事件 " + boundary.getId());

        // 非中断型：宿主 token 一步都不动，另起一条从边界出发的并行分支
        if (boundary.isNonInterrupting()) {
            log.info("流程 {} 节点 {} 上触发**非中断型**边界事件 {}：宿主照常办理，"
                            + "另起一条并行分支",
                    instance.getId(), job.getAttachedToRef(), boundary.getId());
            fireNonInterruptingBoundary(contextForError(instance, definition, execution, null),
                    instance, definition, execution, boundary, job, reason);
            fireJobExecuted(definition, instance.getId(), job, true);
            rearmCycleTimer(definition, instance, job, boundary);
            return instance;
        }

        log.info("流程 {} 节点 {} 被 {} 打断，触发边界事件 {}",
                instance.getId(), job.getAttachedToRef(), reason, boundary.getId());

        // 宿主节点上的待办作废：人已经被打断了，待办还挂着只会让人以为还能办。
        // **parallelMultiple="true" 时只撤本实例那一条** —— 其余实例不受影响，
        // 它们的待办必须还能办。
        boolean perInstance = boundary.isParallelMultiple()
                && hostNode != null && hostNode.isMultiInstance();
        if (insideContainer) {
            Set<String> scopeActivities = new LinkedHashSet<>();
            collectInlineActivities(definition, hostNode.getId(), scopeActivities);
            for (String activityId : scopeActivities) {
                cancelOpenTasks(instance.getId(), activityId, null);
            }
        } else {
            cancelOpenTasks(instance.getId(), job.getAttachedToRef(),
                    perInstance ? job.getExecutionId() : null);
        }

        WfContext context = contextForError(instance, definition, execution, null);
        if (insideContainer) {
            destroyContainerTokens(context, definition, execution, hostNode.getId());
        }
        // 多实例宿主上还要**销毁其余实例的 token**，否则它们永远停在那儿。
        // 必须在 startFrom 之前做：下游的汇合判定与实例终态判定读的都是
        // 「还有没有活跃 token」，带着这些残留 token 往下走会让整条补偿分支
        // 一直等不到「所有人都离开」，于是流程永久不结束且不报错。
        destroyRemainingInstances(context, definition, execution, boundary);
        execution.setActivityId(boundary.getId());
        execution.setState(WfExecution.State.ACTIVE);
        execution.setEnteredTime(new Date());
        // 结论交给 leave() 写成唯一那条记录（见 WfContext#pendingActivityOutcome）。
        // 不在这里单独 recordActivity：那会让边界事件在轨迹上出现两行 ——
        // 一行写打断原因，一行写 completed —— 而"一次节点访问一条"是本引擎的硬约定。
        context.setPendingActivityOutcome(reason);
        engine.startFrom(context, execution);
        persistAll(context);
        finishTransaction(context);
        // 通知放在落库之后：钩子实现方常拿 processInstanceId 去查实例与轨迹，
        // 放在 persistAll 之前它读到的是推进前的旧状态（token 还在宿主节点上、
        // 历史还没记），于是"这个 job 触发后流程走到哪了"这类统计永远差一步
        fireJobExecuted(definition, instance.getId(), job, true);
        return instance;
    }

    /** 这个节点是否（递归）落在指定内联容器的子图里；容器自身不算。 */
    private boolean isActivityWithinInlineContainer(WfDefinition definition,
                                                    String activityId, String containerId) {
        if (activityId == null || containerId == null) {
            return false;
        }
        String scope = definition.inlineScopeOf(activityId);
        while (scope != null && !scope.isEmpty()) {
            if (containerId.equals(scope)) {
                return true;
            }
            scope = definition.inlineScopeOf(scope);
        }
        return false;
    }

    /** 收集一个内联容器里的全部活动 id（含嵌套容器里的）。 */
    private void collectInlineActivities(WfDefinition definition, String containerId,
                                         Set<String> out) {
        for (WfNode child : definition.inlineChildrenOf(containerId)) {
            out.add(child.getId());
            if (definition.isInlineSubProcess(child)) {
                collectInlineActivities(definition, child.getId(), out);
            }
        }
    }

    /** 容器被中断型边界事件打断时，收掉容器内其余尚在运行的 token 及其 job。 */
    private void destroyContainerTokens(WfContext context, WfDefinition definition,
                                        WfExecution execution, String containerId) {
        for (WfExecution other : context.getProcessExecutions()) {
            if (other == null || other.isEnded()) {
                continue;
            }
            if (other.getId() != null && other.getId().equals(execution.getId())) {
                continue;
            }
            if (!isActivityWithinInlineContainer(definition, other.getActivityId(), containerId)) {
                continue;
            }
            other.setState(WfExecution.State.ENDED);
            context.markTouched(other);
            persistence.deleteJobsByExecution(other.getId());
        }
    }

    /**
     * 中断型边界事件触发后，销毁宿主节点上<b>其余未结束的实例 token</b>。
     *
     * <p><b>这是第 33 轮修掉的真缺陷。</b>在此之前 {@link #fireEventBoundary}
     * 只把 job 绑的那一条 token 搬到边界事件上，其余实例的 token 原地不动。
     * 它们的待办被 {@link #cancelOpenTasksOn} 全部作废了（这一半是对的：
     * 人都被打断了，不该还能办），于是它们变成<b>没有待办、没有 job、没有定时器</b>
     * 的僵尸 token —— 永远不会再动，而实例终态判定看的正是"还有没有活跃 token"。
     * 症状是：补救任务办完、token 走到 endEvent 已结束，**实例状态仍停在 ACTIVE**，
     * 没有异常、没有日志、没有故障记录。定时查"在跑的实例"时它永远在那儿。
     *
     * <p>依据：BPMN 2.0 的 {@code parallelMultiple} 默认值是 {@code false}，
     * 含义是「边界事件属于整个活动」，触发时销毁全部实例。Camunda 7 官方
     * BPMN 2.0 实现参考原文（docs.camunda.org/7.3/api-references/bpmn20/，
     * 抓取时确认页面已加载、标题 "BPMN 2.0 Implementation Reference"、333 KB）：
     * "In case of an interrupting boundary event, when the event is caught,
     * all instances that are still active will be destroyed."
     *
     * <p>{@code parallelMultiple="true"} 时<b>只打断本实例</b> —— 那是"每个人
     * 各自有 SLA"的语义，动别人的实例就等于又退回整个活动一起被打断。
     *
     * <p>非多实例宿主进来时这里什么也不做：那种节点上只有一条 token，
     * 而它就是 {@code execution} 本身，已被排除。
     *
     * @return 被销毁的 token 数（用于留痕与排障）
     */
    private int destroyRemainingInstances(WfContext context, WfDefinition definition,
                                          WfExecution execution, WfNode boundary) {
        if (boundary.isParallelMultiple()) {
            return 0;
        }
        String hostNodeId = boundary.getAttachedToRef();
        WfNode host = definition.node(hostNodeId);
        if (host == null || !host.isMultiInstance()) {
            return 0;
        }
        int destroyed = 0;
        for (WfExecution other : context.getProcessExecutions()) {
            if (other == null || other.isEnded()) {
                continue;
            }
            // 快照里的自己那条不能碰（它不是正在推进的那个对象），
            // 也不要按 id 再判一次 —— 与 collapseSiblings 同一套口径
            if (other.getId() != null && other.getId().equals(execution.getId())) {
                continue;
            }
            if (!hostNodeId.equals(other.getActivityId())) {
                continue;
            }
            other.setState(WfExecution.State.ENDED);
            context.markTouched(other);
            destroyed++;
        }
        if (destroyed > 0) {
            // 不静默：销毁了几条 token 必须在轨迹上写一句。
            // 排障的人看到「流程不结束」时，得能直接读出是不是这一步干的
            recordComment(context.getProcessInstanceId(), "system", "job",
                    "多实例节点 " + hostNodeId + " 被边界事件 " + boundary.getId()
                            + " 打断，按 parallelMultiple=" + false
                            + "（整个活动一个边界事件）销毁其余 " + destroyed + " 个实例");
        }
        return destroyed;
    }

    /**
     * 触发<b>非中断型</b>边界事件：宿主 token 一步都不动，另起一条并行分支。
     *
     * <p>与中断型的差别只有"这条 token 从哪来"：
     * <ul>
     *   <li>中断型：把宿主那条 token <b>搬到</b>边界事件上，宿主待办作废
     *       （见 {@link #fireEventBoundary}）。</li>
     *   <li>非中断型：宿主 token 继续停在宿主节点上等人办，
     *       <b>另建</b>一条 token 停在边界事件上，沿边界自己的出线走下去。</li>
     * </ul>
     * 两条 token 随后在下游的汇合点碰头 —— 汇合判定认不认得它们是"同一批"，
     * 靠的是新 token 的 {@code parentId} 指回宿主那条（见 {@code WfEngine#samePeer}，
     * 它把"一方是另一方的父"也算同批）。
     *
     * <p>新 token 挂在宿主那条<b>之下</b>（parentId 指回它），不是为了表示从属，
     * 而是为了让汇合判定认得它们是"同一批"：{@code WfEngine#samePeer} 把
     * "一方是另一方的父"也算同批。挂成兄弟反而不行 —— 那样在汇合点
     * {@code allSiblingsArrived} 找不到彼此，两条 token 会各自穿过去，
     * 出现两条并行的后续路径。
     *
     * <p>没有出线的情况由校验器挡住：那种定义会让这条 token 永远停着。
     */
    private void fireNonInterruptingBoundary(WfContext context, WfProcessInstance instance,
                                             WfDefinition definition, WfExecution hostToken,
                                             WfNode boundary, WfJob job, String reason) {
        WfExecution branch = new WfExecution(idGenerator.nextExecutionId(),
                instance.getId(), boundary.getId());
        branch.setActivityId(boundary.getId());
        branch.setEnteredTime(new Date());
        branch.setState(WfExecution.State.ACTIVE);
        branch.setParentId(hostToken.getId());
        branch.setChild(true);
        // 进上下文之前登记：汇合判定读的是 context.getProcessExecutions()，
        // 而宿主那条必须在里面（它就是这条分支要等的兄弟）
        context.addNewExecution(branch);

        // 结论交给 leave() 写成唯一那条记录（见 WfContext#pendingActivityOutcome）：
        // 不在这里单独 recordActivity，那会让边界事件在轨迹上出现两行
        context.setPendingActivityOutcome(reason);
        context.setCurrentExecution(branch);
        try {
            engine.startFrom(context, branch);
        } finally {
            context.setCurrentExecution(hostToken);
        }
        persistAll(context);
        // 刻意**不**调 resolveCompletion：它在"还有任何一条活跃 token"时就早退，
        // 而这条路径上宿主那条必然还活着（上面那道闸门刚确认过它停在宿主节点上，
        // 否则这里已经 return 了）。所以那个调用在这里可证明是空转 ——
        // 留着它加一句"以防万一"的注释，比不写更糟：它会让人以为实例终态
        // 是靠这一行判出来的。
        // 真正需要重判终态的是**中断型**那条路（那边会结束宿主 token），
        // 它在 fireEventBoundary 末尾调了。
    }

    /**
     * 循环定时器（{@code timeCycle}）响过一次后，把下一次重新挂上。
     *
     * <p><b>只有非中断型边界会走这里</b>：中断型响过之后宿主 token 就走了，
     * 再挂一条也只会撞上 {@link #fireEventBoundary} 开头那道"token 已不在宿主
     * 节点上"的闸门然后什么都不做 —— 挂一条明知不会响的 job 没有意义。
     *
     * <p><b>新建一条 job 而不是改原来那条</b>：执行器是"先删 job 再推进"的
     * （{@code WfJobService#fire}），响的时候那条已经不在库里了。
     * 而且每次触发各占一条记录更利于排障 —— "这个提醒响过几次、每次几点响的"
     * 在轮次记录里一眼可见，不必去数时间戳。
     *
     * <p>响满了就不再挂：无界写法（{@code R/PT10M}）由
     * {@link WfTimerSupport#MAX_CYCLE_FIRES} 兜底，避免一个没人管的单子
     * 被无限催下去、每次还多出一条并行分支。
     */
    private void rearmCycleTimer(WfDefinition definition, WfProcessInstance instance,
                                 WfJob consumed, WfNode boundary) {
        if (boundary.getTimerType() != WfTimerType.CYCLE) {
            return;
        }
        WfTimerSupport.Cycle cycle;
        try {
            cycle = WfTimerSupport.parseCycle(boundary.getTimerExpression());
        } catch (IllegalArgumentException e) {
            // 解析期已经过校验器一道；这里仍失败说明定义被运行时改过
            throw new WfEngineException("循环定时器 " + boundary.getId() + " 的表达式无法解析: "
                    + e.getMessage(), e);
        }
        Date next = WfTimerSupport.nextDueDate(cycle, consumed.getDuedate(),
                consumed.getCycleIndex());
        if (next == null) {
            log.info("循环定时器 {} 已响满 {} 次，不再挂下一次",
                    boundary.getId(), cycle.isUnbounded()
                            ? "硬上限 " + WfTimerSupport.MAX_CYCLE_FIRES : cycle.getMaxFires());
            return;
        }
        WfJob rearmed = new WfJob();
        rearmed.setId(idGenerator.nextJobId());
        rearmed.setProcessInstanceId(consumed.getProcessInstanceId());
        rearmed.setExecutionId(consumed.getExecutionId());
        rearmed.setElementId(consumed.getElementId());
        rearmed.setAttachedToRef(consumed.getAttachedToRef());
        rearmed.setType(consumed.getType());
        rearmed.setDuedate(next);
        rearmed.setCreateTime(new Date());
        rearmed.setRetries(WfJob.DEFAULT_RETRIES);
        rearmed.setCycleIndex(consumed.getCycleIndex() + 1);
        rearmed.nextRevision();
        persistence.saveJob(rearmed);
        log.info("循环定时器 {} 第 {} 次已触发，重新挂下一次：{}",
                boundary.getId(), consumed.getCycleIndex() + 1, next);
    }

    /**
     * 记错误时用谁的名义。
     *
     * <p>优先取 owner（委派态下责任在人身上），其次 assignee。
     * 两者都没有时记 "system" —— 不能写 null，否则"是谁触发的错误"永远查不到。
     */
    private String errorOperator(WfTask task) {
        if (task.getOwner() != null && !task.getOwner().trim().isEmpty()) {
            return task.getOwner();
        }
        if (task.getAssignee() != null && !task.getAssignee().trim().isEmpty()) {
            return task.getAssignee();
        }
        return "system";
    }

    /** 找挂在 host 节点上、且捕获该错误码的边界事件。 */
    private WfNode findErrorBoundary(WfDefinition definition, String hostNodeId,
                                     String errorCode) {
        if (hostNodeId == null || definition.getNodes() == null) {
            return null;
        }
        for (WfNode node : definition.getNodes()) {
            if (node.getType() == WfNodeType.BOUNDARY_EVENT
                    && hostNodeId.equals(node.getAttachedToRef())
                    && node.catchesError(errorCode)) {
                return node;
            }
        }
        return null;
    }

    // ==================== 事件网关 ====================

    /**
     * 事件到达，唤醒它对应的那一条分支，并作废其余分支。
     *
     * <p>这就是"事件定向唤醒 token"的全部机制，共三步：
     * <ol>
     *   <li><b>认领</b>：确认这条 job 的 token 仍停在这个捕获事件上。
     *       token 已经走了还唤醒，等于把流程从别处拽回来 —— 与
     *       {@link #fireEventBoundary} 里那道闸门同构。</li>
     *   <li><b>作废兄弟</b>：把同一网关下其余分支的 token 结束掉、
     *       订阅 job 删掉、轨迹上留一条"未选中"。不这么做的话，
     *       流程会同时跑两条分支然后在汇合点碰头 —— 那不是竞速，是"全都走"。</li>
     *   <li><b>前进</b>：被唤醒的 token 沿自己的出线离开。</li>
     * </ol>
     *
     * <p>兄弟的判定来自<b>流程定义</b>而不是 job 上的某个字段：捕获事件的入线
     * 在部署期就被限定为"只有一条，且来自事件网关"，所以顺着入线就能找到网关，
     * 再顺着网关的出线就能列出全部兄弟。多一份存储就多一处可能与定义不一致的副本。
     *
     * @return 是否真的唤醒了（token 已挪走这类"该响没响"要能被调用方区分开）
     */
    public boolean fireEventGatewayBranch(WfJob job, String userId, String reason) {
        WfProcessInstance instance = requireInstance(job.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            fireJobExecuted(null, instance.getId(), job, false);
            log.warn("流程 {} 已是终态 {}，却还有事件网关订阅 {} 到期，忽略触发",
                    instance.getId(), instance.getStatus(), job.getId());
            return false;
        }
        WfDefinition definition = definitionOf(instance);
        WfExecution token = job.getExecutionId() == null
                ? null : persistence.findExecution(job.getExecutionId());
        if (token == null || token.isEnded()
                || !job.getElementId().equals(token.getActivityId())) {
            // 这道闸门是**第二道**：真正挡住"同一条分支被走两遍"的是下面那句
            // deleteJob（先删再推进），并发投递时后到的那次根本查不到 job。
            // 保留它是为了覆盖"token 挪走了而订阅没被清掉"这种脏数据 ——
            // 此时若继续推进，等于把流程从别处拽回来，而它正在等的那个事件其实已经无关。
            // 返回 false 而不是抛异常，让调用方把它算成"没触发"而不是失败重试。
            fireJobExecuted(definition, instance.getId(), job, false);
            log.info("事件网关订阅 {} 触发时 token 已不在 {} 上（当前 {}），按已唤醒处理",
                    job.getId(), job.getElementId(),
                    token == null ? "不存在" : token.getActivityId());
            return false;
        }

        WfNode catchEvent = definition.node(job.getElementId());
        WfNode gateway = gatewayOf(definition, catchEvent);

        // context 只建对象、不落库也不改状态，**提在 deleteJob 之前**是为了让
        // 「条件不满足」这条路不必先把订阅删掉 ——
        // 条件式事件等的是"下一次事件到达时条件为真"，订阅没了就永远等不到了
        WfContext context = newContext(definition, instance, token);
        context.setProcessExecutions(
                persistence.findExecutionsByProcessInstance(instance.getId()));
        if (!conditionAllowsThisEvent(context, catchEvent, reason)) {
            // 刻意**不删 job、不推进、不作废兄弟分支**：这一格还在等，
            // 只是这一次事件不算它赢。抛出去由调用路径分别处置 ——
            // 消息/信号要把它变成一条说清原因的错（否则会落到
            // 「没有等待消息」那句上，把排障方向带偏到「没人订阅」），
            // 定时器则该静默跳过（它本来就是引擎自己在跑）。
            fireJobExecuted(definition, instance.getId(), job, false);
            throw new WfConditionalEventBlockedException(catchEvent.getId(),
                    conditionOf(catchEvent), reason);
        }

        // 先删再推进：与 WfJobService#fire、completeExternalTask 同一顺序。
        // 并发投递时后到的那次会落到上面那道"token 已挪走"的闸门，
        // 而不是把同一条分支走两遍。
        persistence.deleteJob(job.getId());

        // 触发者要一路带进轨迹与评论：事件网关的竞速结果事后追责时，
        // "这条分支是谁的消息选中的"是第一个要回答的问题
        context.setAuthenticatedUserId(userId == null || userId.trim().isEmpty()
                ? "system" : userId);

        int cancelled = gateway == null ? 0 : cancelSiblingBranches(context, definition, gateway,
                catchEvent.getId());
        recordComment(instance.getId(), context.getAuthenticatedUserId(), "job",
                reason + "，走事件网关分支 " + catchEvent.getId()
                        + (cancelled > 0 ? "，作废其余 " + cancelled + " 条分支" : ""));
        log.info("流程 {} 事件网关 {}：事件 {} 命中分支 {}，作废其余 {} 条",
                instance.getId(), gateway == null ? "?" : gateway.getId(),
                job.getExceptionMessage(), catchEvent.getId(), cancelled);

        // 捕获事件只"等"，没有任何动作要执行，事件到了直接离开。
        // 走 startFrom（它同样是 leave，不是重进）并把触发原因先挂成结果，
        // 让 leave 写出唯一那条活动记录 —— 与 fireEventBoundary 同一套写法。
        // 这样两条分支在轨迹上是对称的：赢的那条记"被什么事件选中的"，
        // 输的那些各记一条 eventGatewayLost；不这么做的话赢的那条压根不出现，
        // 而"这次竞速选中了谁"只能靠猜。
        context.setPendingActivityOutcome(reason);
        engine.startFrom(context, token);
        persistAll(context);
        finishTransaction(context);
        fireJobExecuted(definition, instance.getId(), job, true);
        return true;
    }

    /**
     * 作废同一事件网关下除 {@code winnerId} 外的所有分支。
     *
     * @return 作废了几条
     */
    private int cancelSiblingBranches(WfContext context, WfDefinition definition,
                                      WfNode gateway, String winnerId) {
        List<String> siblingIds = new ArrayList<>();
        for (WfFlow flow : definition.outgoingFlows(gateway.getId())) {
            if (flow.getTargetRef() != null && !flow.getTargetRef().equals(winnerId)) {
                siblingIds.add(flow.getTargetRef());
            }
        }
        if (siblingIds.isEmpty()) {
            return 0;
        }
        int cancelled = 0;
        for (WfExecution execution : context.getProcessExecutions()) {
            if (execution == null || execution.isEnded()) {
                continue;
            }
            if (!siblingIds.contains(execution.getActivityId())) {
                continue;
            }
            // 先撤订阅再结束 token：反过来的话 token 已 ENDED，
            // 而按 executionId 删 job 的那条路径会顺手判"token 不在了"而跳过删除
            deleteCatchJobsOf(context, execution);
            context.recordActivity(execution.getActivityId(), null, "intermediateCatchEvent",
                    "eventGatewayLost");
            execution.setState(WfExecution.State.ENDED);
            // setState 只改内存对象。既有 token 要重新落库必须登记进 touched，
            // 漏了这一句的症状是"内存里作废了、库里还是 WAITING" ——
            // 落选的分支会永远留在那里，流程再也结束不了，而引擎日志一片正常
            context.markTouched(execution);
            cancelled++;
        }
        return cancelled;
    }

    /**
     * 捕获事件所属的事件网关 —— 顺着它唯一的入线找源头。
     *
     * <p>入线不唯一时<b>抛异常</b>而不是返回 {@code null}：返回 null 的话这一轮竞速
     * 会因为"没有网关"而一个兄弟都不作废，流程于是把全部分支都跑一遍 ——
     * 那正是这个功能存在的理由被推翻，且从外面看一切正常。
     * 部署期本来就该拦住这种定义（见 {@code WfDefinitionValidator}），
     * 抛出来是为了让"绕过部署期"这件事本身变得可见。
     *
     * <p>入线唯一但源头不是事件网关时返回 {@code null}，那是合法的：普通的
     * 中间捕获事件（流程里直接写、等消息继续）触发时只前进自己。
     */
    private WfNode gatewayOf(WfDefinition definition, WfNode catchEvent) {
        if (catchEvent == null) {
            throw new WfEngineException("事件网关订阅指向的节点在定义里不存在："
                    + "多半是定义被换过而残留的旧 job");
        }
        // 判定本身在 WfDefinition#gatewayOf（见那里的注释：这份判定现在有四个调用点，
        // 各自抄一份的漂移代价已经超过抽出来的收益）。这里只保留运行期特有的严格性：
        // 入线不唯一时**抛异常**而不是静默返回 null ——
        // 返回 null 的话这一轮竞速会因为"没有网关"而一个兄弟都不作废，
        // 流程于是把全部分支都跑一遍，那正是这个功能存在的理由被推翻，且从外面看一切正常
        WfNode gateway = definition.gatewayOf(catchEvent);
        List<WfFlow> inFlows = definition.incomingFlows(catchEvent.getId());
        if (inFlows.size() != 1) {
            throw new WfEngineException("中间捕获事件 " + catchEvent.getId() + " 有 "
                    + inFlows.size() + " 条入线，认不出它属于哪个事件网关，"
                    + "也就不知道该作废哪些兄弟分支。这是部署期就应当拦下的定义错误");
        }
        return gateway;
    }

    /** 删掉某个 token 上还挂着的捕获事件订阅。 */
    private void deleteCatchJobsOf(WfContext context, WfExecution execution) {
        WfJobQuery query = new WfJobQuery()
                .setProcessInstanceId(execution.getProcessInstanceId())
                .setPageNum(1).setPageSize(200);
        for (WfJob job : persistence.queryJobs(query)) {
            if (job != null && execution.getId().equals(job.getExecutionId())
                    && isEventGatewayJob(job.getType())) {
                persistence.deleteJob(job.getId());
            }
        }
    }

    /**
     * 竞速型 job —— 落选分支清理时按这份名单删。
     *
     * <p>三种竞速形态（消息 / 信号 / 定时器）必须<b>都在</b>名单里：
     * 漏掉一种的症状是"那条分支输掉了，但它的 job 还挂着"，
     * 到点/到事件时它会去触发一条已经不在那一格上的 token。
     * 这不是"顶多多跑一次"，而是流程被静默地多推一次且无人报错。
     */
    private static boolean isEventGatewayJob(WfJobType type) {
        return type == WfJobType.EVENT_MESSAGE
                || type == WfJobType.EVENT_SIGNAL
                || type == WfJobType.EVENT_TIMER;
    }

    /**
     * 事件网关的分支与边界订阅是<b>两种不同的触发后果</b>，所以分两条路走：
     * 边界是"打断宿主"，网关是"竞速兄弟分支"。
     *
     * @return 被唤醒的流程实例；没有匹配分支时返回 {@code null}
     */
    private WfProcessInstance fireEventGatewayBranches(WfJobType type, String eventName,
                                                       String processInstanceId, String userId,
                                                       String comment) {
        String wanted = eventName == null ? null : eventName.trim();
        if (wanted == null || wanted.isEmpty()) {
            throw new WfEngineException("事件名不能为空");
        }
        WfJobQuery query = new WfJobQuery().setType(type);
        if (processInstanceId != null) {
            query.setProcessInstanceId(processInstanceId);
        }
        WfProcessInstance advanced = null;
        int fired = 0;
        // 被条件挡住的分支：有人在等，但这一次不算它赢。
        // **必须与「压根没人等」分开报** —— 两者的处置完全相反
        // （前者去看那个变量当时是多少，后者去建流程），
        // 合成一句「没反应」会把排障方向带偏，而且没人会想到去看条件。
        List<String> blocked = new ArrayList<>();
        for (WfJob job : persistence.queryJobs(query.setPageNum(1).setPageSize(500))) {
            if (!wanted.equals(job.getSubscriptionName())) {
                continue;
            }
            try {
                if (fireEventGatewayBranch(job, userId, type.outcomePrefix() + type.getLabel()
                        + " [" + wanted + "]" + (comment == null ? "" : "：" + comment))) {
                    fired++;
                    advanced = requireInstance(job.getProcessInstanceId());
                }
            } catch (WfConditionalEventBlockedException blockedEx) {
                blocked.add(blockedEx.getMessage());
            }
        }
        if (fired == 0 && !blocked.isEmpty()) {
            throw new WfEngineException(type.getLabel() + " [" + wanted + "] 到了，"
                    + "但没有一条事件网关分支的条件成立，它们仍在等待：\n  "
                    + String.join("\n  ", blocked));
        }
        if (fired > 0) {
            log.info("{} [{}] 唤醒 {} 个事件网关分支", type.getLabel(), wanted, fired);
        }
        return advanced;
    }

    /**
     * 外部任务完成：让 token 在原地继续往下走。
     *
     * <p>放在 runtime 而不是外部任务服务里，是因为上下文的构造与落库管线只有这里有
     * （{@code newContext} + {@code persistAll} + {@code resolveCompletion}），
     * 在外面复制一份的结果是两条管线各自漂移，而漂移的表现是"外部任务完成后流程没往下走"。
     *
     * @param jobId     外部任务 job 的 id
     * @param workerId  完成人（记入评论与轨迹，便于追责）
     * @param variables 外部返回的变量
     */
    public WfProcessInstance completeExternalTask(String jobId, String workerId,
                                                   Map<String, Object> variables) {
        return completeExternalTask(jobId, workerId, variables, null);
    }

    /**
     * 外部任务完成（带局部变量）。
     *
     * <p>{@code localVariables} 只写在 token 本身，不覆盖流程实例级变量；
     * 它们随 token 后续流转继续对该 token 可见。流程变量先合并，
     * 局部变量后合并，保证同一 token 上的局部值胜出。
     */
    public WfProcessInstance completeExternalTask(String jobId, String workerId,
                                                   Map<String, Object> variables,
                                                   Map<String, Object> localVariables) {
        com.zifang.z.wf.core.model.WfJob job = persistence.findJob(jobId);
        if (job == null) {
            throw new WfEngineException("外部任务不存在: " + jobId);
        }
        WfProcessInstance instance = requireInstance(job.getProcessInstanceId());
        WfDefinition definition = definitionOf(instance);
        WfExecution token = job.getExecutionId() == null
                ? null : persistence.findExecution(job.getExecutionId());
        if (token == null || token.isEnded()
                || !job.getElementId().equals(token.getActivityId())) {
            // token 必须仍停在这一步。token 早就走了还推进，等于把流程从别处拽下来 ——
            // 与 fireEventBoundary 里那道同构的闸门是同一个道理。
            //
            // 走不到这里的最常见情形是 worker 超时重发：那时 job 已被上一个 complete
            // 删掉，requireLockHolder 会先报"外部任务不存在"。能落到这里的要么是
            // 清理逻辑漏了一步，要么是并发下有人绕过了锁校验。
            //
            // 返回当前实例而不是抛异常：worker 需要知道"不用再做了"，
            // 抛异常会让它无限重试
            log.info("外部任务 {} 提交时 token 已不在节点 {} 上（当前 {}），按重复提交处理",
                    jobId, job.getElementId(),
                    token == null ? "不存在" : token.getActivityId());
            return instance;
        }
        if (variables != null && !variables.isEmpty()) {
            instance.getVariables().putAll(variables);
        }
        if (localVariables != null && !localVariables.isEmpty()) {
            if (token.getVariables() == null) {
                token.setVariables(new HashMap<String, Object>());
            }
            token.getVariables().putAll(localVariables);
        }
        recordComment(instance.getId(), workerId, "external",
                "外部任务 [" + job.getTopic() + "] 完成"
                        + (variables == null || variables.isEmpty() ? "" : "，结果 " + variables));

        // 显式删掉，顺序与 WfJobService#fire 一致（先删再推进）。
        //
        // 实测：startFrom 里的 leave 会 clearJobsOf(token)，落库时顺带把本 token 上的
        // job 全撤掉，所以这一步在当前路径上并非必需。仍然显式删是为了不把
        // 「这件事办完了」寄托在一个间接机制上 —— 那个机制服务于定时器边界
        // （token 离开节点时撤掉它起过的表），语义是"清本节点的旧表"，
        // 与"这件外部任务完结了"不是一回事。
        persistence.deleteJob(jobId);

        WfContext context = contextForError(instance, definition, token, null);
        context.setAuthenticatedUserId(workerId);
        engine.startFrom(context, token);
        persistAll(context);
        finishTransaction(context);
        return instance;
    }

    /**
     * 外部任务把「外部系统出的结果」交回流程 —— 不是成功，也不是可重试的失败，
     * 而是一个<b>带错误码的业务错误</b>，流程上配了错误边界来接它。
     *
     * <p>第 41 轮补上的入口。在此之前 worker 只有 {@link #completeExternalTask}
     * 与 {@code WfExternalTaskService#fail}：成功交差，或者失败重试到死。
     * 而"外部系统明确告诉你它失败了、并且带了错误码"这种最常见的情形
     * <b>根本无法表达</b> —— 只能一路 fail 到重试耗尽，
     * 流程上配好的错误边界从头到尾不会被触发，job 躺在库里等人。
     *
     * <p>与 {@link #handleBpmnError} 是<b>兄弟而不是替代</b>：那条以任务为中心
     * （要一个 open 的 taskId），这条以 job 为中心 —— 外部任务在引擎里
     * 根本没有 {@code WfTask}。真正共用的只有「找边界 → 没有就终止 / 有就搬 token」
     * 那一段，也就是 {@link #routeToErrorBoundary} 与 {@link #terminateForUncaughtError}。
     * 那两段**不能各写一份**：写两份的症状不是代码重复，
     * 而是两条路的行为会悄悄漂，而只测其中一条的测试永远发现不了。
     *
     * <p><b>先删 job 再路由</b>，顺序与 {@link #completeExternalTask} 一致。
     * 实测（反向验证 M8）这行<b>删掉也不会红</b>：终止那条路里
     * {@code cancelOpenTasks} 最后一步是 {@code deleteJobsByProcessInstance}，
     * 路由那条路里 {@code startFrom} 的 leave 会 {@code clearJobsOf(token)} ——
     * 两套彼此独立的间接机制各自把那只 job 撤了。
     * 留着这一行是因为<b>两者都不是这件事的保证</b>：
     * 前者存在的理由是「实例收尾要把表清干净」，后者是「token 离开了节点要撤表」，
     * 与「这件外部任务完结了」不是一回事。哪天其中一条为了别的理由收窄，
     * 活就会留下来被重新领一遍，而外部动作通常不可重入。
     * 更要紧的是<b>次序</b>：先删的话，路由中途抛异常也只剩下「这次没成」，
     * 而不会留下一只还能被领走的活 —— 那等于让同一个外部动作做第二遍。
     *
     * <p><b>token 已经不在节点上时返回当前实例而不抛异常</b>，
     * 与 {@link #completeExternalTask} 同一把尺子：worker 超时重发是常态，
     * 而第一次可能已经把流程推走了。它需要知道的是"不用再做了"，
     * 抛异常会让它无限重试一件已经办完的事。
     *
     * @param jobId 领到的外部任务 id（锁归属由 {@code WfExternalTaskService} 校验）
     * @return 被触发后流程实例的最新状态
     */
    public WfProcessInstance handleExternalBpmnError(String jobId, String workerId,
                                                     String errorCode, String message,
                                                     Map<String, Object> variables) {
        WfJob job = persistence.findJob(jobId);
        if (job == null) {
            throw new WfEngineException("外部任务不存在: " + jobId);
        }
        WfProcessInstance instance = requireInstance(job.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            throw new WfEngineException("流程实例已结束，无法再路由错误: " + instance.getId());
        }
        requireErrorCode(errorCode);
        WfDefinition definition = definitionOf(instance);
        String nodeId = job.getElementId();
        WfExecution token = job.getExecutionId() == null
                ? null : persistence.findExecution(job.getExecutionId());
        if (token == null || token.isEnded() || !nodeId.equals(token.getActivityId())) {
            log.info("外部任务 {} 报错时 token 已不在节点 {} 上（当前 {}），按重复提交处理",
                    jobId, nodeId, token == null ? "不存在" : token.getActivityId());
            return instance;
        }
        WfNode boundary = findErrorBoundary(definition, nodeId, errorCode);

        // ---- 留痕：轨迹上一条（人看）+ 历史故障一行（排障查） ----
        //
        // 刻意放在闸门**之后**：闸门没过意味着**什么都没做**（不是锁持有者、
        // 或者 worker 超时重发），那时留下一条"失败过"就是在骗人。
        //
        // 第 40 轮挂了两处独立的失败写入点，这里是第三处。漏掉它的症状不是少一行记录，
        // 而是「外部任务带着错误码失败过」这件事在历史里彻底查不到 ——
        // 而那恰恰是最需要事后复盘的一类：谁在什么时候报了哪个码。
        recordComment(instance.getId(), workerId, "error",
                "外部任务 [" + job.getTopic() + "] 在节点 " + nodeId
                        + " 抛出 BPMN 错误 [" + errorCode + "]: " + message);
        // 错误码进消息正文而**不进 errorType**：那个字段是"异常类名"，
        // 而 BPMN 错误码不是 Java 类。塞进去会让「按异常类型筛」筛出一堆不相干的行，
        // 而筛出来的行看上去又完全合规 —— 那是更难查的一种错。
        incidentHistory.recordFailure(job,
                "外部任务 BPMN 错误 [" + errorCode + "]: " + message);
        log.warn("流程 {} 外部任务 [{}] 在节点 {} 抛出 BPMN 错误 [{}]: {}",
                instance.getId(), job.getTopic(), nodeId, errorCode, message);

        // 先删后路由，理由见上面那段
        persistence.deleteJob(jobId);

        if (boundary == null) {
            return terminateForUncaughtError(instance, nodeId, errorCode, message,
                    "节点 " + nodeId + " 上没有匹配该错误码的边界事件");
        }
        return routeToErrorBoundary(instance, definition, boundary, token,
                errorCode, variables);
    }

    /**
     * 续跑一个异步 job —— 异步前置与异步后置共用这一个入口。
     *
     * <p>两者的区别全部落在 {@link WfEngine#resumeEnter} 与
     * {@link WfEngine#resumeLeave} 上：前置要把节点真的跑一遍，后置只补"离开"这个动作。
     * 放在一个方法里而不是两个，是因为它们的校验、事务边界、落库管线完全一样，
     * 拆开会各自漂移 —— 而漂移的表现是"异步 job 执行了但流程没动"。
     *
     * <p>先删 job 再续跑，顺序与 {@code WfJobService#fire}、
     * {@link #completeExternalTask} 一致：异步 job 排一次队执行一次，
     * 留着会被下一次扫描再执行一遍。前置的话节点行为会被跑第二遍
     * （delegate 调两次、审批任务重建），后置的话流程会多走一格。
     *
     * @return 是否真的续跑了（流程已结束、token 已挪走这类"该做没做"要能被区分开）
     */
    public boolean executeAsyncJob(com.zifang.z.wf.core.model.WfJob job) {
        com.zifang.z.wf.core.model.WfJobType type = job.getType();
        boolean before = type == com.zifang.z.wf.core.model.WfJobType.ASYNC_BEFORE;
        boolean after = type == com.zifang.z.wf.core.model.WfJobType.ASYNC_AFTER;
        if (!before && !after) {
            throw new WfEngineException("job " + job.getId() + " 不是异步 job（类型 "
                    + type + "），不能按异步续跑处理");
        }
        WfProcessInstance instance = requireInstance(job.getProcessInstanceId());
        if (instance.getStatus().isTerminal()) {
            // 流程已经结束还在续跑：多半是残留 job（清理逻辑漏了）。
            // 返回 false 而不是抛异常 —— 抛出去会被执行器算成失败并重试，
            // 而重试永远不会有用
            // 传 null 定义的道理同 fireEventBoundary 的终态早退：
            // 流程已终态，定义可能已删，强行取会抛 —— 而这里正是不该抛的地方
            fireJobExecuted(null, instance.getId(), job, false);
            log.warn("流程 {} 已是终态 {}，却还有异步 job {} 待续跑，忽略",
                    instance.getId(), instance.getStatus(), job.getId());
            return false;
        }
        WfDefinition definition = definitionOf(instance);
        WfNode node = definition.node(job.getElementId());
        if (node == null) {
            throw new WfEngineException("异步 job " + job.getId() + " 指向的节点不存在: "
                    + job.getElementId() + "。流程定义可能在 job 建立后被替换过");
        }
        WfExecution token = job.getExecutionId() == null
                ? null : persistence.findExecution(job.getExecutionId());
        // token 必须还停在这一步上。早就走了还续跑，等于把流程从别处拽回来 ——
        // 与 fireEventBoundary / completeExternalTask 里的同构闸门是同一个道理。
        if (token == null || token.isEnded() || !job.getElementId().equals(token.getActivityId())) {
            fireJobExecuted(definition, instance.getId(), job, false);
            log.info("异步 job {} 续跑时 token 已不在节点 {} 上（当前 {}），忽略",
                    job.getId(), job.getElementId(),
                    token == null ? "不存在" : token.getActivityId());
            return false;
        }

        recordComment(instance.getId(), "system", "job",
                (before ? "异步前置" : "异步后置") + "续跑节点 " + node.getId());
        persistence.deleteJob(job.getId());

        WfContext context = contextForError(instance, definition, token, null);
        context.setAuthenticatedUserId("system");
        if (before) {
            engine.resumeEnter(context, token);
        } else {
            engine.resumeLeave(context, token);
        }
        persistAll(context);
        finishTransaction(context);
        fireJobExecuted(definition, instance.getId(), job, true);
        log.info("流程 {} 的异步{} job {} 已续跑，token 位于 {}",
                instance.getId(), before ? "前置" : "后置", job.getId(), token.getActivityId());
        return true;
    }

    /**
     * 建一次推进的上下文，并把钩子分发器挂上去。
     *
     * <p><b>必须走这里而不是直接 {@code engine.newContext}</b>：漏掉一处就等于
     * 那条路径上的流转钩子静默不触发 —— 而"接口在、方法有、就是不响"是最难查的一类。
     * 新增推进入口时照此调用即可。
     */
    // ==================== 迁移 ====================

    /**
     * 实例迁移 —— 把 token 强行挪到指定节点并从那里继续。
     *
     * <p><b>与 {@code WfTaskService#jump} 的区别是「有没有待办可跳」</b>：
     * jump 的入口是任务 id，所以一条正在等消息、信号、定时器或外部 worker 的流程
     * 压根跳不动 —— 它没有任务。而"改流程时把在途的单迁过去"恰恰最常发生在这种单上：
     * 它已经等了很久，业务方决定不再等事件，直接走人工。
     *
     * <p>迁移必须把源节点上"正在等的那些东西"一并撤掉，否则会出现一个 token
     * 同时被两个东西盯着的情况：事件照常到达时照样会推进这条已经迁走的分支，
     * 于是流程在一个节点上被走两遍。撤的四样：源节点上的待办、该 token 上的 job、
     * 该 token 的到达记录（否则汇合会误判它已经到过）。
     *
     * <p><b>不检查图上是否可达</b>，与 jump 同一理由：运营改流程后图往往已经对不上，
     * 强行校验可达性等于"运营改一次流程就得重画一遍"。代价是可能跳到图外节点，
     * 因此目标节点必须在定义里存在。
     *
     * @param sourceActivityId 只迁移停在这个节点上的 token；{@code null} 表示
     *                         迁移该实例<b>全部</b>未结束的 token
     * @return 被迁移的流程实例
     */
    public WfProcessInstance move(String processInstanceId, String targetActivityId,
                                   String sourceActivityId, String operatorId,
                                   String reason, Map<String, Object> variables) {
        WfProcessInstance instance = requireInstance(processInstanceId);
        if (instance.getStatus().isTerminal()) {
            throw new WfEngineException("流程实例 " + processInstanceId + " 已是终态 "
                    + instance.getStatus() + "，无法迁移");
        }
        WfDefinition definition = definitionOf(instance);
        if (definition.node(targetActivityId) == null) {
            throw new WfEngineException("迁移目标节点不存在于流程定义 " + definition.getKey()
                    + " 中: " + targetActivityId);
        }
        if (targetActivityId.equals(sourceActivityId)) {
            // 不是死代码：source 为 null 且实例只有一条 token 时，源与目标会是同一个节点。
            // 不挡住的话会走完"撤光待办与 job、再原地进入"这一整套，结果是待办被重建
            throw new WfEngineException("迁移目标与当前节点相同: " + targetActivityId
                    + "。这多半是漏传了 sourceActivityId —— "
                    + "不给源就表示迁移全部 token，而实例当前只有这一条");
        }

        List<WfExecution> candidates = new ArrayList<>();
        for (WfExecution execution : persistence.findExecutionsByProcessInstance(processInstanceId)) {
            if (execution == null || execution.isEnded()) {
                continue;
            }
            if (sourceActivityId == null || sourceActivityId.trim().isEmpty()
                    || sourceActivityId.equals(execution.getActivityId())) {
                candidates.add(execution);
            }
        }
        if (candidates.isEmpty()) {
            throw new WfEngineException("流程实例 " + processInstanceId + " 上没有可迁移的 token"
                    + (sourceActivityId == null ? ""
                    : "（找的是停在 " + sourceActivityId + " 上的）")
                    + "。已结束的 token 不参与迁移 —— 拿它去改会造出一条孤儿记录");
        }

        recordComment(processInstanceId,
                operatorId == null || operatorId.trim().isEmpty() ? "system" : operatorId,
                "move", "迁移到节点 " + targetActivityId + "：迁走 " + candidates.size()
                + " 条 token（原位置 "
                + candidates.get(0).getActivityId() + "）"
                + (reason == null || reason.trim().isEmpty() ? "" : "。原因: " + reason));

        // 先把源节点上的待办统一撤掉，再逐条迁移。
        // 顺序有讲究：先撤后迁，中间不存在"待办还挂在已经被迁走的节点上"的窗口。
        // 撤待办这件事放在循环外而不是逐条做，是因为它是**按节点**的，
        // 而逐条做会让人误以为每条 token 只带走自己那条 —— 多实例节点上
        // 一个节点有 N 条 token N 个待办，这个区别不是笔误：
        // 撤错了会留下"token 还在原地但待办没了"的死分支，永远办不完也查不出来。
        // 对 move 来说这个节点的所有 token 都在 candidates 里，所以按节点撤是安全的。
        Set<String> sourceNodes = new LinkedHashSet<>();
        for (WfExecution execution : candidates) {
            sourceNodes.add(execution.getActivityId());
        }
        for (String sourceNode : sourceNodes) {
            cancelOpenTasksOn(processInstanceId, sourceNode);
        }

        // 变量在循环外并一次：往 instance 上 putAll 是幂等的，
        // 放进循环里只会让人误以为每条 token 拿到的是不同的一份
        if (variables != null && !variables.isEmpty()) {
            instance.getVariables().putAll(variables);
        }
        for (WfExecution execution : candidates) {
            migrateToken(instance, definition, execution, targetActivityId, operatorId,
                    reason == null || reason.trim().isEmpty()
                            ? "（迁移）" : "（迁移: " + reason + "）");
        }
        log.info("流程 {} 迁移到 {}: 迁走 {} 条 token，操作人={}",
                processInstanceId, targetActivityId, candidates.size(), operatorId);
        return instance;
    }

    /**
     * 把<b>一条</b> token 从它当前所在节点迁到目标节点。
     *
     * <p>{@link #move} 与 {@code WfTaskService#jump} 共用这一段。两者本质是同一个动作的
     * 不同粒度 —— 迁整个实例里符合条件的所有 token，还是只迁某个待办所在的那一条 ——
     * 拆成两份写，代价是修一处漏一处，而漏的那处症状还极不直观
     * （本轮 {@code jump} 就是漏了"重新进入目标节点"这步，跳过去没有待办、
     * 流程一路跑到了结束，看上去像跳转功能坏了）。
     *
     * <p>能合在这里还有一个前提：context 构造、{@code hookDispatcher} 挂载、
     * {@code persistAll} 与终态判定<b>全都在本类</b>里完成。
     * 分出去一份就等于"有的迁移带生命周期钩子、有的不带"，
     * 而钩子差异不会报错，只会让一半的迁移绕过审批前置校验。
     *
     * <p><b>不管源节点上遗留的待办</b>，那是调用方的策略，因为两者对"源节点"的定义不同：
     * {@link #move} 是按节点整体腾空（该节点所有 token 都在迁走），所以在循环前统一撤；
     * {@code jump} 只针对一条 token，它自己的待办已经由 jump 办结了，
     * 而同一个节点上<b>别的</b> token 的待办必须留着 —— 一起撤掉会让那些分支
     * 停在原地却没有待办，既办不完也查不出来。
     *
     * @param traceLabel 写进轨迹的来源标注，如 {@code "（迁移: 改流程）"} / {@code "（跳转）"}
     */
    void migrateToken(WfProcessInstance instance, WfDefinition definition, WfExecution execution,
                      String targetActivityId, String operatorId, String traceLabel) {
        String processInstanceId = instance.getId();
        String from = execution.getActivityId();
        // 1. 撤掉这条 token 上的 job（消息订阅 / 事件网关分支 / 定时器 / 外部任务）。
        //    漏掉的话事件照常到达会推进一条已经迁走的分支 —— 同一个节点被走两遍
        cancelJobsOf(processInstanceId, execution.getId());
        // 2. 清到达记录：token 换了位置，"它到过哪些节点"这件事也得跟着改。
        // 先把现状说清楚，免得下一个读代码的人被注释带偏：
        // 这份列表目前**只写不读** —— 汇合判定 allSiblingsArrived 比的是兄弟 token 的
        // activityId，不查它。所以清不清当前都不改变行为（反向验证摘掉这一行，
        // 本轮 17 条用例全绿，证实了这点）。
        // 仍然清，是因为这份记录随 token 落库，而它描述的是一件已经变了的事实：
        // 留着等于给将来"拿它做判定"的代码埋一份脏数据。
        // 顺带一提，WfExecution#arriveAt 的注释写着"汇合判定用"，那个说法现在也不准确 ——
        // 汇合逻辑改用 activityId 比较之后就没再查过它。
        execution.clearArrived();

        WfContext context = newContext(definition, instance, execution);
        context.setAuthenticatedUserId(operatorId);
        context.setSubProcessLauncher(this);
        context.setProcessExecutions(
                persistence.findExecutionsByProcessInstance(processInstanceId));
        execution.setActivityId(targetActivityId);
        execution.setState(WfExecution.State.ACTIVE);
        execution.setEnteredTime(new Date());
        // 迁移记录记在**源**节点上，不靠 pendingActivityOutcome。
        // 目标节点会在它自己离开时写它那一条（人工节点 = 办结时），
        // 而源节点这次是被我们直接改掉 activityId 的、走不到 leave，
        // 所以不补这一条的话轨迹上会凭空少一次"等主管批"，
        // 看起来就像流程是从事件网关直接到了 manual
        WfNode source = definition.node(from);
        context.recordActivity(from, source == null ? null : source.getName(),
                source == null ? null : source.getType().bpmnName(),
                "→ " + targetActivityId + traceLabel);
        // enterAt 而不是 advance/startFrom：目标节点一次都没跑过，
        // 用 leave 会直接沿它的出线跳过去 —— "迁到人工节点却没有待办"
        engine.enterAt(context, execution);
        persistAll(context);
        finishTransaction(context);
    }

    /**
     * 撤掉某个 token 上挂着的全部 job。
     *
     * <p>按 executionId 逐条删而不是按类型删：迁移不关心它是等消息、等定时器
     * 还是等外部 worker，漏掉任何一类都会留下"一个 token 被两个东西盯着"的状态。
     */
    private void cancelJobsOf(String processInstanceId, String executionId) {
        if (executionId == null) {
            return;
        }
        List<WfJob> jobs = persistence.queryJobs(new WfJobQuery()
                .setProcessInstanceId(processInstanceId).setPageNum(1).setPageSize(500));
        if (jobs == null) {
            return;
        }
        for (WfJob job : jobs) {
            if (job != null && executionId.equals(job.getExecutionId())) {
                persistence.deleteJob(job.getId());
            }
        }
    }

    /**
     * 本服务使用的引擎。
     *
     * <p>存在的理由是<b>结构性的</b>：{@code WfTaskService#jump} 曾经自己
     * {@code new WfEngine()}，于是跳转丢掉自定义的行为注册表、表达式求值器配置
     * 与 id 生成器 —— 同一份流程，跳转前后的节点行为可能不是同一套。
     * 把引擎从这里暴露出去而不是给 {@code WfTaskService} 加构造参数，
     * 是为了让"用同一个引擎"成为**没法搞错**的形态而不是一条约定。
     */
    public WfEngine getEngine() {
        return engine;
    }

    private WfContext newContext(WfDefinition definition, WfProcessInstance instance,
                                 WfExecution execution) {
        WfContext context = engine.newContext(definition, instance, execution);
        context.setHookDispatcher(hookDispatcher);
        // 历史级别随这一次推进走下去（第 42 轮）：活动的登记发生在引擎内部，
        // 闸门必须在这一层的上下文里，service 层拦不到
        context.setHistoryLevel(historyLevel);
        context.setCompensationThrowHandler(this::applyExplicitCompensations);
        return context;
    }

    /**
     * 执行 {@code intermediateThrowEvent + compensateEventDefinition} 请求的补偿。
     * 在抛出节点离开前同步跑完，保证「先退后进」。
     */
    private void applyExplicitCompensations(WfContext context) {
        if (context.getCompensationThrowRequests().isEmpty()) {
            return;
        }
        saveCompensations(context);
        WfProcessInstance instance = context.getProcessInstance();
        if (instance == null || instance.getId() == null) {
            return;
        }
        String processInstanceId = instance.getId();
        List<WfCompensationEntry> entries = persistence.findCompensations(processInstanceId);
        if (entries == null || entries.isEmpty()) {
            return;
        }
        for (String[] request : context.getCompensationThrowRequests()) {
            String targetRef = request[0];
            String scope = request[1] == null ? "" : request[1];
            for (int i = entries.size() - 1; i >= 0; i--) {
                WfCompensationEntry entry = entries.get(i);
                if (entry.isDone() || !scope.equals(nullToEmpty(entry.getScope()))) {
                    continue;
                }
                if (targetRef != null && !targetRef.trim().isEmpty()
                        && !targetRef.trim().equals(entry.getActivityId())) {
                    continue;
                }
                compensateOne(context, instance, entry);
            }
        }
    }

    private WfContext contextForError(WfProcessInstance instance, WfDefinition definition,
                                      WfExecution execution, Map<String, Object> variables) {
        WfContext context = newContext(definition, instance, execution);
        context.setSubProcessLauncher(this);
        context.setVariables(variables);
        context.setProcessExecutions(
                persistence.findExecutionsByProcessInstance(instance.getId()));
        return context;
    }

    private void cancelOpenTasks(String processInstanceId) {
        cancelOpenTasksOn(processInstanceId, null);
    }

    /** 作废未完成任务；{@code nodeId} 非 null 时只作废该节点上的。 */
    private void cancelOpenTasksOn(String processInstanceId, String nodeId) {
        cancelOpenTasks(processInstanceId, nodeId, null);
    }

    /**
     * 作废未完成任务。
     *
     * @param onlyExecutionId 非 {@code null} 时<b>只作废这一条 token 上的</b>待办。
     *        {@code parallelMultiple="true"} 的边界必须走这个口径 ——
     *        按节点撤会把同一活动里<b>其余实例</b>的待办一起撤掉，
     *        症状是「只打断一个人，另外两个人的待办却也消失了」：
     *        他们的 token 还在（图上还看得出在办），待办没了（待办列表上空了），
     *        两者对不上且没有任何报错。
     *        {@code WfTaskQuery} 没有 executionId 条件（它是对外的查表 API，
     *        而「同节点的不同实例」是引擎内部靠 executionId 区分的），所以在内存里筛。
     */
    private void cancelOpenTasks(String processInstanceId, String nodeId, String onlyExecutionId) {
        WfTaskQuery query = new WfTaskQuery().setProcessInstanceId(processInstanceId)
                .setOpenOnly(true).setPageNum(1).setPageSize(Integer.MAX_VALUE);
        if (nodeId != null) {
            query.setDefinitionId(nodeId);
        }
        // 先把要作废的收齐：作废之后就查不到了（openOnly 只看未完成），
        // 分两个循环的话第二个循环永远空转，定时器一个都撤不掉
        List<WfTask> pendingTasks = new ArrayList<>();
        for (WfTask candidate : persistence.queryTasks(query)) {
            if (onlyExecutionId != null && !onlyExecutionId.equals(candidate.getExecutionId())) {
                continue;
            }
            pendingTasks.add(candidate);
        }
        for (WfTask pending : pendingTasks) {
            pending.setStatus(WfTask.Status.CANCELLED);
            pending.setEndTime(new Date());
            pending.nextRevision();
            persistence.saveTask(pending);
            // 人是被边界事件打断的，不是办结的：必须发 fireDeleted 而不是
            // fireAfterComplete，否则审批方收到的是"办结成功"的通知
            hookDispatcher.fireDeleted(pending.getId(), pending.getAssignee(),
                    processInstanceId, "boundary-interrupted");
        }
        // 同步撤掉对应的定时器：
        // nodeId 非 null 时流程本身还活着（走补偿分支），只撤这个节点 token 上的表；
        // 为 null 时整个实例都要收尾，按实例清。
        if (nodeId != null) {
            for (WfTask pending : pendingTasks) {
                if (pending.getExecutionId() != null) {
                    persistence.deleteJobsByExecution(pending.getExecutionId());
                }
            }
        } else {
            persistence.deleteJobsByProcessInstance(processInstanceId);
        }
    }

    // ==================== 子流程 ====================
    @Override
    public String launch(WfContext context, com.zifang.z.wf.core.definition.WfNode node,
                         WfExecution execution) {
        String calledKey = node.getCalledElementKey();
        // 被调流程不存在时必须让父流程失败。旧实现在这里 catch 住所有异常、
        // 记一条 __wf_sub_error_ 变量就放行，于是"调子流程算价"这一步静默失败，
        // 主流程照样一路跑完并报完成 —— 而下一步拿到的是空结果。
        // 与 serviceTask 的 delegate 同理：这一步没做，不能装作做过。
        WfDefinition subDefinition = repositoryService.getLatestDefinition(calledKey);

        // 子流程继承父流程变量（浅拷贝：子流程改自己的变量不影响父）
        Map<String, Object> subVariables = new HashMap<>(context.getProcessInstance().getVariables());
        String subInstanceId = startProcessInstance(subDefinition, null,
                context.getAuthenticatedUserId(), null, subVariables);
        context.setVariable(SUB_INSTANCE_PREFIX + node.getId(), subInstanceId);
        backfillCallResult(context, node, subInstanceId);
        log.info("启动子流程: node={}, 子流程定义={}, 子实例={}",
                node.getId(), calledKey, subInstanceId);
        return subInstanceId;
    }

    /**
     * 被调流程的结果回填到父流程变量。
     *
     * <p>此前 {@code WfNode#resultExpression} 在 callActivity 上是<b>死字段</b>：
     * 解析器把它读进节点、校验器也不管，但 launch 从不求值它 ——
     * 作者写 {@code zifang:resultExpression="..."} 期望拿到子流程结果，
     * 实际永远是 null，而流程照常完成。
     *
     * <p><b>为什么拆成 resultVariable + resultExpression 两个属性</b>，
     * 而不靠"剥掉 {@code ${}} 剩下的就是变量名"来猜：
     * {@code ${a + b}} 和 {@code a + b} 都是合法表达式，前者求值、后者是字面量，
     * 从字符串形状根本分不出"这段是要算的"还是"这段是要写进哪个变量的"。
     * 猜错的后果是静默把值写进一个没人读的变量。
     * 所以和 Camunda 一样：{@code resultVariable} 存名字（要写进哪），
     * {@code resultExpression} 存表达式（怎么算）。两个都不配时，
     * 结果落在固定名 {@link #SUB_RESULT_VARIABLE} 上。
     */
    private void backfillCallResult(WfContext context,
                                    com.zifang.z.wf.core.definition.WfNode node,
                                    String subInstanceId) {
        WfProcessInstance child = persistence.findProcessInstance(subInstanceId);
        if (child == null) {
            throw new WfEngineException("子流程实例不存在，无法回填结果: " + subInstanceId);
        }

        String target = node.getResultVariable();
        String expression = node.getResultExpression();
        boolean hasTarget = target != null && !target.trim().isEmpty();
        boolean hasExpression = expression != null && !expression.trim().isEmpty();

        if (!hasTarget && !hasExpression) {
            // 什么都没配：结果仍要能取到，否则子流程算出来的东西无处可取
            context.setVariable(SUB_RESULT_VARIABLE, child.getResult());
            context.setVariable(SUB_INSTANCE_VARIABLE, subInstanceId);
            return;
        }
        if (hasTarget && !hasExpression) {
            // 只配了变量名：直接把子流程的流程结果放进去，这是最常见的用法
            context.setVariable(target.trim(), child.getResult());
            context.setVariable(SUB_INSTANCE_VARIABLE, subInstanceId);
            return;
        }

        Map<String, Object> merged = new HashMap<>(context.mergedVariables());
        merged.putAll(child.getVariables());
        merged.put(SUB_RESULT_VARIABLE, child.getResult());
        merged.put(SUB_INSTANCE_VARIABLE, subInstanceId);
        Object value = context.getExpressionEvaluator()
                .evalRaw(expression, merged);

        // 配了表达式但没配变量名：结果只能落固定名，否则无处安放
        String name = hasTarget ? target.trim() : SUB_RESULT_VARIABLE;
        context.setVariable(name, value);
        log.info("回填子流程结果: node={} 变量={} 值={}", node.getId(), name, value);
    }

    // ==================== 内部 ====================

    /**
     * 把 context 里攒下的 token / 任务 / 历史统一落库。
     * <p>顺序有讲究：先 token 再任务（任务外键指向 token），最后实例（实例是聚合根）。
     */
    private void persistAll(WfContext context) {
        // ---- 0. 任务创建前置钩子（可否决）：必须跑在任何落库之前 ----
        // 放在保存任务的循环里逐个判，会留下"token 已落库、任务没落、instance 也没落"的
        // 撕裂写（persistAll 的顺序是 token → task → history → instance）。
        // 钩子是在"创建审批任务"这个动作上表达意见，早于任何持久化才谈得上"否决"。
        fireBeforeCreateHooks(context);

        // 本次 persistAll 已落库的 token id（防同一 token 被重复写）。
        // 必须是**方法局部变量**：service 是单例且被多线程共享，
        // 放字段里会让 A 请求的 token 混进 B 请求的去重表 → B 的 token 漏存。
        List<String> persisted = new ArrayList<>();

        // 已存在的 token 必须先落：引擎在 leave() 里改的就是它（推进位置、置 ENDED），
        // 而它既不在 newExecutions（本次没新建）也不在 touchedExecutions（只记了汇合折叠）
        // 里 —— 漏存的后果是"任务已办结但 token 仍停在原节点"，
        // 表现为流程永远 ACTIVE、待办点不动。
        persistExecutionOnce(context, context.getCurrentExecution(), persisted);
        for (WfExecution execution : context.getNewExecutions()) {
            persistExecutionOnce(context, execution, persisted);
        }
        for (WfExecution execution : context.getTouchedExecutions()) {
            persistExecutionOnce(context, execution, persisted);
        }
        for (WfTask task : context.getCreatedTasks()) {
            if (task.getId() == null) {
                task.setId(idGenerator.nextTaskId());
            }
            persistence.saveTask(task);
            hookDispatcher.fireAfterCreate(task.getId(), task.getAssignee(), task.getProcessInstanceId());
            if (task.getAssignee() != null) {
                hookDispatcher.notifyTaskAssigned(task.getId(), task.getProcessInstanceId(),
                        task.getAssignee(), context.getProcessInstance().getDefinitionKey(),
                        context.getProcessInstance().getVariables());
            }
        }
        for (WfActivityInstance history : context.getActivityHistory()) {
            if (history.getId() == null) {
                history.setId(idGenerator.nextActivityId());
            }
            persistence.saveActivityInstance(history);
        }
        persistJobs(context);
        WfProcessInstance instance = context.getProcessInstance();
        instance.nextRevision();
        persistence.saveProcessInstance(instance);
    }

    /**
     * 落本次推进产生的 job，并撤掉已离开节点的 job。
     *
     * <p>顺序是"先撤后建"：token 挂在一个既有定时器边界的节点上又离开它时，
     * 先撤才能保证它不会在同一次推进里既被删又被建回来。
     * 反过来的话，每绕一圈回同一个节点就会多留一只永远不响的旧表。
     */
    /**
     * 通知钩子：排上了一个 job。
     *
     * <p>从 {@link #persistJobs} 里抽出来是因为除了"本次推进新建的 job"，
     * 还有别处也会建 job（比如外部任务失败后写 duedate 重建一条重试记录）。
     */
    /**
     * 通知钩子：一个 job 执行完了。
     *
     * <p>所有触发路径（定时器/边界事件、消息信号、异步续跑）都走它，
     * 免得每加一种 job 就得记得补一处 —— 那正是 §3 审计里"实现了但从不触发"的成因。
     *
     * @param success true=真的推进了；false=这次没推进（流程已结束、token 已挪走）。
     *               报成 true 会让"执行成功率"这个指标凭空好看
     */
    private void fireJobExecuted(WfDefinition definition, String processInstanceId,
                                 WfJob job, boolean success) {
        hookDispatcher.fireJobExecuted(definition == null ? null : definition.getKey(),
                processInstanceId, job.getId(),
                job.getType() == null ? null : job.getType().name(), job.getElementId(), success);
    }

    private void fireJobScheduled(WfDefinition definition, String processInstanceId, WfJob job) {
        hookDispatcher.fireJobScheduled(definition == null ? null : definition.getKey(),
                processInstanceId, job.getId(),
                job.getType() == null ? null : job.getType().name(), job.getElementId());
    }

    private void persistJobs(WfContext context) {
        for (String executionId : context.getJobsToClearByExecution()) {
            persistence.deleteJobsByExecution(executionId);
        }
        for (WfJob job : context.getCreatedJobs()) {
            if (job.getId() == null) {
                job.setId(idGenerator.nextJobId());
            }
            persistence.saveJob(job);
            // 必须在 saveJob 之后触发：钩子实现方常拿 jobId 去查表，
            // 报一个还不存在的 id 会让"统计 job 排队"这件事第一次就失败
            fireJobScheduled(context.getDefinition(), context.getProcessInstanceId(), job);
        }
    }

    /**
     * 任务创建前置钩子（可否决）。
     *
     * <p>跑在 {@link #persistAll} 的最前面，早于任何持久化：
     * 钩子是在"创建审批任务"这个动作上表达意见，被否决时必须一个字节都没落库。
     *
     * <p>否决一律抛 {@link WfEngineException}，与 {@code onBeforeComplete} 的否决口径一致
     * （都映射成 HTTP 400）。不选"静默跳过这个任务"是因为那样 token 会停在本节点
     * 且没有任何待办可办 —— 表现为流程永远 ACTIVE 且待办点不动，是最难排查的一类挂起。
     */
    private void fireBeforeCreateHooks(WfContext context) {
        for (WfTask task : context.getCreatedTasks()) {
            if (task.getId() == null) {
                // 提前分配：钩子拿得到 taskId 才能把它写进审计/告警上下文
                task.setId(idGenerator.nextTaskId());
            }
            if (!hookDispatcher.fireBeforeCreate(task.getId(), task.getAssignee(),
                    task.getVariables())) {
                throw new WfEngineException("任务创建被钩子否决: "
                        + (task.getName() != null ? task.getName() : task.getDefinitionId()));
            }
        }
    }

    /**
     * 落一个 token，同 id 只落一次（currentExecution 常同时出现在 new / touched 里）。
     */
    private void persistExecutionOnce(WfContext context, WfExecution execution,
                                      List<String> persistedIds) {
        if (execution == null || execution.getId() == null) {
            return;
        }
        if (persistedIds.contains(execution.getId())) {
            return;
        }
        persistedIds.add(execution.getId());
        persistence.saveExecution(execution);
    }

    /**
     * 推进后判定流程是否完成。
     *
     * <p>判据是<b>存储层的真实状态</b>，不是引擎内存里的推测：
     * "全部 token 已结束 <b>且</b> 没有未完成任务 ⇒ 完成"。
     *
     * <p>为什么要两个条件：只判 token 会漏掉"token 已走到 endEvent 但任务还开着"
     * （并发办结两个任务时的竞态）；只判任务会在"任务被 terminate 作废"时误判完成。
     * 引擎内部做这个判断不可靠 —— 它看不见别的请求建的 token 与任务，
     * 而那正是多节点部署下的常态。
     */
    /**
     * 事务收口：判完成 → 投递本次推进登记的抛事件 → 必要时刷新调用方持有的实例快照。
     *
     * <p><b>所有推进路径都必须走这一个方法</b>，而不是各自在末尾调
     * {@link #resolveCompletion}。理由是"抛事件的投递"必须紧跟在落库之后，
     * 而推进路径有十来条（启动 / 办结 / 迁移 / 边界触发 / 异步续跑 / 外部任务 …），
     * 逐条各写一遍迟早会漏掉某一条 —— 漏掉的那条症状是
     * 「这条路径上抛的事件从来没送出去」，而流程看上去完全正常。
     */
    private void finishTransaction(WfContext context) {
        saveCompensations(context);
        // 补偿必须排在终止**之前**：Camunda 的语义是「撤销时先退后撤」，
        // 顺序反过来等于先把要退的东西毁掉再去做补偿 ——
        // 而补偿处理器往往要把那份数据找回来才能退。
        applyCompensation(context);
        applyTerminateScope(context);
        resolveCompletion(context);
        boolean hadEvent = !context.getPendingEvents().isEmpty();
        drainPendingEvents(context);
        if (hadEvent) {
            WfProcessInstance self = context.getProcessInstance();
            if (self != null && self.getId() != null) {
                refreshInstanceInPlace(self);
            }
        }
    }

    /**
     * 把本次推进登记的补偿<b>落库</b>（第 37 轮）。
     *
     * <p>引擎只登记意图（{@code WfContext.getPendingCompensations()}），
     * 落库在这里做 —— 与 {@code terminateScope} / {@code pendingEvents} 同一套形状。
     *
     * <p><b>seq 必须接着已有登记往下排</b>：实例跑过几轮之后表里已经有几十行，
     * 每条新登记都从 1 开始会让两次登记拿到同一个 seq，
     * 而逆序补偿靠 seq 定序，同 seq 就是随机序。
     */
    private void saveCompensations(WfContext context) {
        List<String> pending = context.getPendingCompensations();
        WfProcessInstance instance = context.getProcessInstance();
        if (pending == null || pending.isEmpty() || instance == null
                || instance.getId() == null) {
            return;
        }
        String processInstanceId = instance.getId();
        long base = 0;
        for (WfCompensationEntry existing : persistence.findCompensations(processInstanceId)) {
            base = Math.max(base, existing.getSeq());
        }
        long seq = base;
        for (String activityId : pending) {
            WfCompensationEntry entry = new WfCompensationEntry();
            entry.setId(idGenerator.nextCompensationId());
            entry.setProcessInstanceId(processInstanceId);
            entry.setActivityId(activityId);
            entry.setScope(context.getCompensationScopeOf(activityId));
            entry.setSeq(++seq);
            entry.setRegisteredAt(new Date());
            persistence.saveCompensation(entry);
        }
        context.getPendingCompensations().clear();
    }

    /**
     * 撤销发生时<b>逆序执行补偿</b>（第 37 轮）。
     *
     * <p><b>本轮只有作用域终止会触发补偿</b>（{@code terminateEndEvent}）。
     * Camunda 的 {@code cancelEndEvent} 与 {@code transaction} 也走这里 ——
     * 那两个元素要到第 38 轮，届时只补触发点，本方法不变。
     *
     * <p><b>逆序不是风格问题</b>：后做的先撤。退款在退订之前做完是对的，
     * 反过来会把钱退在已经作废的订单上。
     *
     * <p><b>只退同一作用域</b>：内层子流程终止不能顺手撤掉外层已完成的步骤 ——
     * 那些步骤在流程层面仍然是有效的。
     */
    private void applyCompensation(WfContext context) {
        // 两个触发源共用这一个执行入口（第 37/38 轮）：
        // ① cancelEndEvent —— 取消，先退后继续
        // ② terminateEndEvent —— 终止，先退后收（Camunda：撤销时同样先退）
        //
        // 刻意不分成两个方法：补偿的逆序、退过的登记、临时 token、
        // 退不动的留痕 —— 这些逻辑一份就够，而两份实现里改一处忘另一处，
        // 症状是「事务取消不退款、终止却退款」。
        boolean byCancel = context.isCompensateRequested();
        boolean byTerminate = context.isTerminateRequested();
        if (!byCancel && !byTerminate) {
            return;
        }
        WfProcessInstance instance = context.getProcessInstance();
        if (instance == null || instance.getId() == null) {
            return;
        }
        String processInstanceId = instance.getId();
        // 优先取「取消」登记的那个作用域：进程级取消会同时登记退与终止，
        // 两者作用域都是空串，取谁都一样；容器级取消则根本不会登记终止。
        String scope = byCancel ? context.getCompensateScope() : context.getTerminateScope();
        List<WfCompensationEntry> entries = persistence.findCompensations(processInstanceId);
        if (entries == null || entries.isEmpty()) {
            return;
        }
        // 逆序：后做的先撤。entries 本身按 seq 正序（见 WfPersistence#findCompensations），
        // 从尾部往前取就是逆序 —— 不在这里重新排序是为了让「取出来的顺序 == 退的顺序」
        // 这件事在读代码时一眼可见，而不是要读者自己去对 sort 的方向。
        for (int i = entries.size() - 1; i >= 0; i--) {
            WfCompensationEntry entry = entries.get(i);
            if (entry.isDone() || !scope.equals(nullToEmpty(entry.getScope()))) {
                continue;
            }
            compensateOne(context, instance, entry);
        }
    }

    private static String nullToEmpty(String value) {
        return StringUtil.nullToEmpty(value);
    }

    /**
     * 执行一条登记对应的补偿：建一条**临时 token** 指向补偿处理器，跑完即结束。
     *
     * <p>为什么需要 token：{@code WfJavaDelegate#execute(context, execution)} 要 execution，
     * 而业务方的 delegate 普遍从它上面读实例 id 与变量 —— 直接反射调 handler
     * 等于把这些契约全废掉，让补偿处理器与同名的正常 serviceTask 行为不一致。
     *
     * <p>临时 token 跑完自己就结束了：补偿处理器按 BPMN 规范<b>没有出线</b>
     * （本仓的校验器强制这一点），{@code WfEngine#leave} 遇到没有出线的节点
     * 会正常结束这条 token。所以这里不需要额外收尾。
     */
    private void compensateOne(WfContext context, WfProcessInstance instance,
                               WfCompensationEntry entry) {
        WfDefinition definition = context.getDefinition();
        String targetId = entry.getActivityId();
        List<WfNode> boundaries = definition.compensationBoundariesOf(targetId);
        if (boundaries.isEmpty()) {
            // 登记的行找不到边界事件（定义被换过版本、或 activityRef 指错了）。
            // 记一条评论而不是静默跳过：静默跳过的后果是「该退的没退」且无人知晓 ——
            // 而终止照样发生、实例照样完成，轨迹上一片正常。
            recordComment(instance.getId(), null, "compensation",
                    "补偿登记 " + entry.getId() + " 指向的活动 " + targetId
                            + " 在当前版本的定义里没有补偿边界事件，无法补偿。"
                            + "多半是定义换版本后登记行留了下来");
            log.warn("流程 {} 的补偿登记 {} 找不到活动 {} 的补偿边界事件",
                    instance.getId(), entry.getId(), targetId);
            return;
        }
        context.setInCompensation(true);
        try {
            for (WfNode boundary : boundaries) {
                for (WfNode handler : definition.compensationHandlersOf(boundary.getId())) {
                    runCompensationHandler(context, instance, entry, handler);
                }
            }
        } finally {
            context.setInCompensation(false);
        }
        persistence.markCompensated(entry.getId(), new Date());
    }

    private void runCompensationHandler(WfContext context, WfProcessInstance instance,
                                        WfCompensationEntry entry, WfNode handler) {
        WfExecution token = new WfExecution(idGenerator.nextExecutionId(),
                instance.getId(), handler.getId());
        token.setState(WfExecution.State.ACTIVE);
        token.setEnteredTime(new Date());
        persistence.saveExecution(token);

        WfContext handlerContext = newContext(context.getDefinition(), instance, token);
        handlerContext.setInCompensation(true);
        handlerContext.setProcessExecutions(
                persistence.findExecutionsByProcessInstance(instance.getId()));
        engine.enterAt(handlerContext, token);
        persistAll(handlerContext);
    }

    /**
     * 执行本次推进登记的<b>作用域终止</b>（{@code terminateEndEvent}，第 36 轮）。
     *
     * <p><b>必须排在 {@link #resolveCompletion} 之前。</b>
     * 那道判定读的是存储层的真实状态（「全部 token 已结束且没有未完成任务 ⇒ 完成」），
     * 而终止恰恰是去把「其余 token」结束掉、把待办作废掉 ——
     * 排在它之后的话，进程级的终止结束时实例上还有别的 token，
     * 判定结果是"没完成"，于是流程停在一个**已经被终止**的实例上：
     * 状态是 ACTIVE，待办没了，没有任何 job 也不会再推进，永久停死。
     *
     * <p><b>不做半套</b>：只结束 token 不作废待办的话，待办会永远挂在办理人列表里
     * （token 没了，没人能再办结它）；只作废待办不结束 token 的话，
     * 汇合判定会去等一条已经不存在的分支。两者都必须是"没有任何活动的东西"。
     */
    private void applyTerminateScope(WfContext context) {
        if (!context.isTerminateRequested()) {
            return;
        }
        String scope = context.getTerminateScope();
        WfDefinition definition = context.getDefinition();
        WfProcessInstance instance = context.getProcessInstance();
        if (instance == null || instance.getId() == null) {
            return;
        }
        String processInstanceId = instance.getId();
        String scopeLabel = scope.isEmpty() ? "整个流程实例" : "内联子流程 " + scope;

        int endedTokens = 0;
        int cancelledTasks = 0;
        int removedJobs = 0;

        // ---- 1. 结束该作用域内的 token ----
        for (WfExecution execution
                : persistence.findExecutionsByProcessInstance(processInstanceId)) {
            // **用 isEnded() 而不是「状态是不是 ACTIVE」**：
            // 停在人工任务上的 token 状态是 WAITING 而不是 ACTIVE，
            // 按 ACTIVE 过滤会把**所有带待办的 token**整体跳过去 ——
            // 而那正是终止要收掉的主体。症状是「待办没了、token 还在」，
            // 于是 resolveCompletion 看到还有活 token，实例永远停在 ACTIVE。
            // resolveCompletion 用的也是 isEnded()，两处必须是同一把尺子。
            if (execution == null || execution.isEnded()) {
                continue;
            }
            // 当前这条 token 由引擎安置好了（进程级已置 ENDED，子流程级要沿出线走），
            // 不能在这里一起结束掉 —— 子流程级那一条一结束，父流程就断了
            WfExecution current = context.getCurrentExecution();
            String currentId = current == null ? null : current.getId();
            if (currentId != null && currentId.equals(execution.getId())) {
                continue;
            }
            if (!inScope(definition, execution, scope)) {
                continue;
            }
            execution.setState(WfExecution.State.ENDED);
            persistence.saveExecution(execution);
            endedTokens++;
        }

        // ---- 2. 作废该作用域内的待办 ----
        WfTaskQuery taskQuery = new WfTaskQuery().setProcessInstanceId(processInstanceId)
                .setOpenOnly(true).setPageNum(1).setPageSize(Integer.MAX_VALUE);
        // 先收齐再作废：作废之后就查不到了（openOnly 只看未完成），
        // 分两个循环的话第二个永远空转 —— 与 cancelOpenTasks 同一个坑
        List<WfTask> doomed = new ArrayList<>();
        for (WfTask task : persistence.queryTasks(taskQuery)) {
            if (task.getDefinitionId() != null && inScope(definition, task.getDefinitionId(), scope)) {
                doomed.add(task);
            }
        }
        for (WfTask task : doomed) {
            task.setStatus(WfTask.Status.CANCELLED);
            task.setEndTime(new Date());
            task.nextRevision();
            persistence.saveTask(task);
            // 人是被终止打断的，不是办结的：发 fireDeleted 而不是 fireAfterComplete，
            // 否则办理人收到的是"这单办完了"
            hookDispatcher.fireDeleted(task.getId(), task.getAssignee(),
                    processInstanceId, "terminated");
            cancelledTasks++;
        }

        // ---- 3. 撤掉该作用域内的 job ----
        // 不撤的后果比前两项隐蔽：被撤掉的分支上若还挂着定时器/消息订阅，
        // 事件照样会被投递到一条**已经结束**的 token 上 ——
        // 症状是「流程早就终止了，之后每收一个定时器就报一次找不到 token」
        WfJobQuery jobQuery = new WfJobQuery().setProcessInstanceId(processInstanceId)
                .setPageNum(1).setPageSize(Integer.MAX_VALUE);
        List<WfJob> jobs = persistence.queryJobs(jobQuery);
        for (WfJob job : jobs) {
            if (job.getElementId() != null && inScope(definition, job.getElementId(), scope)) {
                persistence.deleteJob(job.getId());
                removedJobs++;
            }
        }

        // ---- 4. 留痕 ----
        // 「谁在什么时候把哪一片一起收掉了」是排障时第一个要问的问题，
        // 而终止在业务上通常**看不出是谁触发的**（一条分支自己走完了而已）
        recordComment(processInstanceId, context.getAuthenticatedUserId(), "terminate",
                "terminateEndEvent 终止了" + scopeLabel
                        + "：结束 token " + endedTokens + " 条、作废待办 " + cancelledTasks
                        + " 条、撤销 job " + removedJobs + " 条");
        log.info("流程 {} 的 {} 被 terminateEndEvent 终止: token={} 待办={} job={}",
                processInstanceId, scopeLabel, endedTokens, cancelledTasks, removedJobs);
    }

    /**
     * 某条 token（或某个节点）是否落在指定作用域里。
     *
     * <p><b>归属认不出来时判「不在」而不是「在」</b>：
     * {@link WfDefinition#inlineScopeOf} 对定义里找不到的节点返回 {@code null}，
     * 那种 token 的归属是未知的。把它算进"在作用域内"会让终止顺手结束掉
     * 本来不该结束的分支 —— 而终止不可撤销，误杀比漏杀贵得多。
     */
    private boolean inScope(WfDefinition definition, WfExecution execution, String scope) {
        return execution.getActivityId() != null
                && inScope(definition, execution.getActivityId(), scope);
    }

    private boolean inScope(WfDefinition definition, String activityId, String scope) {
        if (definition == null || activityId == null) {
            return false;
        }
        String actual = definition.inlineScopeOf(activityId);
        return actual != null && actual.equals(scope);
    }

    /**
     * 把 {@code intermediateThrowEvent} 登记的事件真正投出去。
     *
     * <p><b>必须在 {@link #persistAll} 之后。</b>behavior 跑在单实例事务内部，
     * 当场投出去的话，被唤醒的那条会读到尚未落库的旧状态并据此推进，
     * 随后外层把新状态写回 —— 内层的推进被覆盖，现象是"事件到了但流程没动"，
     * 而且没有任何异常。
     *
     * <p><b>用队列而不是单次 for 循环</b>：投递会推进别的流程实例，
     * 那条实例里可能又有抛事件。队列让它们在同一个收口里依次发完，
     * 深度不受嵌套调用限制。上限 {@link #MAX_PENDING_EVENT_DRAIN} 是安全阀：
     * 互相抛事件的两个流程会无限互相触发，而那属于流程设计问题，
     * 引擎该在这里停下来并说清楚，而不是把线程耗死。
     */
    private void drainPendingEvents(WfContext context) {
        List<WfPendingEvent> queue = pendingEventQueue.get();
        queue.addAll(context.getPendingEvents());
        context.getPendingEvents().clear();
        if (queue.isEmpty()) {
            return;
        }
        int[] depth = pendingDrainDepth.get();
        if (depth[0] > 0) {
            // 内层只入队，直接返回。
            //
            // 这一句是关键：**drainer 必须唯一**。若每一层都自己把队列发完，
            // 那么最内层那次调用会把整个队列清空，外层的 while 循环
            // 第二次迭代时队列必为空 —— 循环就成了不承重的装饰，
            // 「只发一批」与「发到空」两种写法给出完全一样的结果。
            // 让最外层当唯一 drainer，循环才真的决定"发不发得完"。
            return;
        }
        depth[0] = 1;
        int drained = 0;
        try {
            while (!queue.isEmpty()) {
                if (++drained > MAX_PENDING_EVENT_DRAIN) {
                    List<String> stuck = new ArrayList<>();
                    for (WfPendingEvent event : queue) {
                        stuck.add(event.toString());
                    }
                    queue.clear();
                    throw new WfEngineException("抛事件投递超过上限 " + MAX_PENDING_EVENT_DRAIN
                            + " 条，通常是两个流程互相抛事件、彼此唤醒。"
                            + "未投递的: " + stuck
                            + "。请把其中一个改成接收方（消息/信号边界或中间捕获事件），"
                            + "或给两个事件名加区分");
                }
                deliverPendingEvent(queue.remove(0));
            }
        } finally {
            depth[0] = 0;
        }
    }

    private void deliverPendingEvent(WfPendingEvent event) {
        WfProcessInstance source = event.getSourceProcessInstanceId() == null ? null
                : persistence.findProcessInstance(event.getSourceProcessInstanceId());
        String comment = "抛事件节点 " + event.getSourceActivityId()
                + " 投递" + (event.getKind() == WfPendingEvent.Kind.SIGNAL ? "信号 "
                : event.getKind() == WfPendingEvent.Kind.ESCALATION ? "升级 " : "消息 ")
                + event.getEventName();
        if (event.getKind() == WfPendingEvent.Kind.ESCALATION) {
            deliverEscalation(event, source, comment);
            return;
        }
        if (event.getKind() == WfPendingEvent.Kind.SIGNAL) {
            List<WfProcessInstance> advanced = broadcastSignalOrNull(event.getEventName(),
                    source == null ? "system" : source.getStartUserId(),
                    event.getVariables(), comment);
            // 唤醒 0 个订阅者**不是错误**：抛事件是"我发出一条事实"，
            // 有没有人听不改变它该继续往下走。与 triggerMessage 的差别就在这里 ——
            // 那是查找式调用（"找到并推进那一条"，找不到就是调用方错了），
            // 这里是发布式动作。为"没人听"留下这一条记录，
            // 免得它变成一次无人知晓的静默。
            log.info("{}：唤醒 {} 个订阅者", comment, advanced.size());
            if (source != null) {
                recordComment(source.getId(), "system", "event", comment
                                + "（唤醒 " + advanced.size() + " 个订阅者）");
            }
            return;
        }
        // 消息是点对点：0 个订阅者同样是正常的（见上），
        // 但**多于一个**必须报错 —— 投递方必须知道自己的消息被谁接了，
        // 而三个候选时它不知道。静默挑一个等于把消息投给了错误的单。
        WfProcessInstance hit = triggerMessageOrNull(event.getEventName(),
                event.getSourceProcessInstanceId(),
                source == null ? "system" : source.getStartUserId(),
                event.getVariables(), comment);
        log.info("{}：{}", comment, hit == null ? "当前没有订阅者" : "已被 " + hit.getId() + " 接走");
        if (source != null) {
            recordComment(source.getId(),
                    "system", "event", comment
                            + (hit == null ? "（当前没有订阅者）" : "（已被 " + hit.getId() + " 接走）"));
        }
    }

    /**
     * 按 escalationCode 升级所有在等的流程实例。
     *
     * <p>与 {@link #broadcastSignal} 的差别只有一处，但那一处正是要害：
     * 信号叫醒一条分支，升级<b>打断宿主</b>（待办作废、token 沿边界出线走）。
     * 所以它不并进广播，而是单独一个入口 —— 让调用方在代码里就能看出
     * 自己正在做的是"通知"还是"打断"。
     *
     * <p>注意它<b>不替作者换人</b>：打断之后沿边界自己的出线走下去，
     * 那一段该派给谁由出线上写的 assignee 决定。
     *
     * <p>零个订阅者返回空列表而**不报错**：与抛信号同一条约定。
     *
     * @return 被升级的流程实例（可能为空）
     */
    public List<WfProcessInstance> escalate(String escalationCode, String userId,
                                            String comment) {
        if (escalationCode == null || escalationCode.trim().isEmpty()) {
            throw new WfEngineException("升级码不能为空 —— "
                    + "没有它就没有「升级给谁」这个答案");
        }
        return fireAllSubscriptions(WfJobType.ESCALATION, escalationCode, userId, comment);
    }

    /**
     * 升级投递：按 escalationCode 叫醒<b>所有</b>在等的升级边界订阅。
     *
     * <p><b>与信号广播的区别在于后果</b>：信号叫醒的是一条分支，
     * 而升级会去打断宿主（待办作废、token 搬到边界上）。
     * 所以它单独走一条投递路径，
     * 而不是复用 {@link #broadcastSignal} —— 复用的话两者的差别只剩一个
     * "名字长得像不像"，而那个差别对应的是完全不同的业务后果。
     *
     * <p><b>零个订阅者不是错误</b>：与抛信号同一条约定 ——
     * 升级是"我发出一条事实"，有没有人在等不改变它该继续往下走。
     * 但要留痕（写评论），免得它变成一次无人知晓的静默。
     */
    private void deliverEscalation(WfPendingEvent event, WfProcessInstance source,
                                   String comment) {
        List<WfProcessInstance> escalated = escalate(event.getEventName(),
                source == null ? "system" : source.getStartUserId(), comment);
        log.info("{}：升级 {} 个流程实例", comment, escalated.size());
        if (source != null) {
            recordComment(source.getId(), "system", "event", comment
                            + "（升级 " + escalated.size() + " 个流程实例）");
        }
    }

    /**
     * 消息投递：把 {@link #triggerMessage} 的"零候选即报错"改成"返回 null"。
     *
     * <p>不直接改 {@code triggerMessage} 本身 —— 那是查找式入口，
     * 找不到就报错是对的，改了会让所有外部调用方失去保护。
     */
    private WfProcessInstance triggerMessageOrNull(String messageName, String sourceInstanceId,
                                                   String userId, Map<String, Object> variables,
                                                   String comment) {
        try {
            return triggerMessage(messageName, null, userId, variables, comment);
        } catch (WfEngineException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("没有等待消息")) {
                return null;
            }
            throw ex;
        }
    }

    /**
     * 信号广播：把 {@link #broadcastSignal} 的"零订阅即报错"改成"返回空列表"。
     *
     * <p>与 {@link #triggerMessageOrNull} 同一理由：抛事件是发布式动作，
     * 有没有人听不改变它该继续往下走。改的是**抛事件这条路径**，
     * 外部调用方用的 {@code broadcastSignal} 仍然零订阅即报错。
     */
    private List<WfProcessInstance> broadcastSignalOrNull(String signalName, String userId,
                                                          Map<String, Object> variables,
                                                          String comment) {
        try {
            return broadcastSignal(signalName, userId, variables, comment);
        } catch (WfEngineException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("没有等待信号")) {
                return new ArrayList<WfProcessInstance>();
            }
            throw ex;
        }
    }

    /** 就地刷新：把库里的最新状态写回调用方持有的这个对象。 */
    private void refreshInstanceInPlace(WfProcessInstance held) {
        WfProcessInstance fresh = persistence.findProcessInstance(held.getId());
        if (fresh == null) {
            return;
        }
        held.setStatus(fresh.getStatus());
        held.setResult(fresh.getResult());
        held.setEndTime(fresh.getEndTime());
        held.setStartTime(fresh.getStartTime());
        held.setSuspendReason(fresh.getSuspendReason());
        held.setDeleteReason(fresh.getDeleteReason());
        held.setRevision(fresh.getRevision());
        held.setVariables(new HashMap<>(fresh.getVariables()));
    }

    private void resolveCompletion(WfContext context) {
        WfProcessInstance instance = context.getProcessInstance();
        if (instance.getStatus() != null && instance.getStatus().isTerminal()) {
            return;
        }
        String processId = instance.getId();

        boolean anyActiveToken = false;
        for (WfExecution execution : persistence.findExecutionsByProcessInstance(processId)) {
            if (!execution.isEnded()) {
                anyActiveToken = true;
                break;
            }
        }
        if (anyActiveToken) {
            return;
        }
        boolean hasOpenTask = !persistence.queryTasks(new WfTaskQuery()
                .setProcessInstanceId(processId).setOpenOnly(true)).isEmpty();
        if (hasOpenTask) {
            return;
        }

        instance.setStatus(WfProcessStatus.COMPLETED);
        instance.setEndTime(new Date());
        if (instance.getResult() == null) {
            instance.setResult(context.getProcessResult() == null ? "completed" : context.getProcessResult());
        }
        instance.nextRevision();
        persistence.saveProcessInstance(instance);
        // 兜底：正常路径上 leave() 已按 token 撤过表，这里是第二道。
        // 它存在是因为"撤表"有若干条旁路会绕过 leave —— 并行分支汇合时被折叠掉的
        // token、流程定义被替换后残留的表。前者让定时器在 token 早就不存在时去触发
        // 一条已经走完的分支，后者让到点的表去一个已不存在的流程实例上找宿主。
        // 代价是这一句无法单独反向验证：正常路径上它总是被 leave 兜住，
        // 功能测试对它天然无区分（同"分页下推"那类行为等价的防护）。
        persistence.deleteJobsByProcessInstance(processId);
        log.info("流程完成: processInstanceId={}, result={}", processId, instance.getResult());
    }

    /**
     * 取实例对应的流程定义（按实例记录的版本）。
     */
    private WfDefinition definitionOf(WfProcessInstance instance) {
        return repositoryService.getDefinitionOrLatest(
                instance.getDefinitionKey(), instance.getDefinitionVersion());
    }

    private WfProcessInstance requireInstance(String id) {
        WfProcessInstance instance = persistence.findProcessInstance(id);
        if (instance == null) {
            throw new WfEngineException("流程实例不存在: " + id);
        }
        return instance;
    }

    private WfTask requireTask(String id) {
        WfTask task = persistence.findTask(id);
        if (task == null) {
            throw new WfEngineException("任务不存在: " + id);
        }
        return task;
    }
}
