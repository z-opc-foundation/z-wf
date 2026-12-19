package com.zifang.z.wf.web.api;

import com.zifang.util.core.meta.Result;
import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.api.annotation.BizField;
import com.zifang.z.meta.api.annotation.BizParam;
import com.zifang.z.wf.core.model.WfProcessInstance;
import com.zifang.z.wf.core.service.WfExternalTaskService;
import com.zifang.z.wf.core.view.WfExternalTaskView;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部任务 —— 流程里交给外部 worker 做的那一步。
 *
 * <p>基址 {@code /api/wf/external-tasks}。
 *
 * <p><b>为什么不并进 {@code WfTaskController}</b>：认领待办与领外部活看起来都是"拿件活来做"，
 * 但语义相反。待办的领取是<b>互斥且立即</b>的（认领完别人就看不到了），
 * 外部活的领取是<b>租约制</b>（到期会被重新领走），且两者落在不同的载体上
 * （WfTask vs WfJob）。混在一起迟早有人按待办的直觉去调外部接口 ——
 * 少了租约，于是 worker 崩了流程就永远卡住。
 *
 * @author zifang
 */
@RestController
@RequestMapping("/api/wf/external-tasks")
public class WfExternalTaskController {

    @Resource
    private WfExternalTaskService externalTaskService;

    @PostMapping("/fetch")
    @BizApi(summary = "fetch", description = "", tags = { "z-wf" })
    public Result<List<WfExternalTaskView>> fetch(@RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) FetchRequest request) {
        if (request == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体不能为空");
        }
        return Result.success(externalTaskService.fetchAndLock(request.getTopic(),
                request.getWorkerId(), request.getMaxTasks() == null ? 10 : request.getMaxTasks(),
                request.getLeaseMillis() == null ? 0L : request.getLeaseMillis()));
    }

    @PostMapping("/{taskId}/complete")
    @BizApi(summary = "complete", description = "", tags = { "z-wf" })
    public Result<Map<String, Object>> complete(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId,
                                                @RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) CompleteRequest request) {
        if (request == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体不能为空");
        }
        WfProcessInstance instance = externalTaskService.complete(taskId,
                request.getWorkerId(), request.getVariables(), request.getLocalVariables());
        return Result.success(toInstanceView(instance));
    }

    @PostMapping("/{taskId}/priority")
    @BizApi(summary = "setPriority", description = "", tags = { "z-wf" })
    public Result<Void> setPriority(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId,
                                    @RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) PriorityRequest request) {
        if (request == null || request.getPriority() == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体与 priority 不能为空");
        }
        externalTaskService.setPriority(taskId, request.getWorkerId(), request.getPriority());
        return Result.success();
    }

    @PostMapping("/{taskId}/local-variables")
    @BizApi(summary = "setVariablesLocal", description = "", tags = { "z-wf" })
    public Result<Void> setVariablesLocal(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId,
                                          @RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) LocalVariablesRequest request) {
        if (request == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体不能为空");
        }
        externalTaskService.setVariablesLocal(taskId, request.getWorkerId(), request.getVariables());
        return Result.success();
    }

    @PostMapping("/{taskId}/fail")
    @BizApi(summary = "fail", description = "", tags = { "z-wf" })
    public Result<Void> fail(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId, @RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) FailRequest request) {
        if (request == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体不能为空");
        }
        externalTaskService.fail(taskId, request.getWorkerId(), request.getErrorMessage(),
                request.getRetryDelayMillis() == null ? 0L : request.getRetryDelayMillis());
        return Result.success();
    }

    @PostMapping("/{taskId}/bpmn-error")
    @BizApi(summary = "bpmnError", description = "", tags = { "z-wf" })
    public Result<Map<String, Object>> bpmnError(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId,
                                                 @RequestBody @BizParam(name = "request", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.BODY) BpmnErrorRequest request) {
        if (request == null) {
            throw new com.zifang.z.wf.core.service.WfEngineException("请求体不能为空");
        }
        WfProcessInstance instance = externalTaskService.handleBpmnError(taskId,
                request.getWorkerId(), request.getErrorCode(), request.getErrorMessage(),
                request.getVariables());
        return Result.success(toInstanceView(instance));
    }

    @PostMapping("/{taskId}/release")
    @BizApi(summary = "release", description = "", tags = { "z-wf" })
    public Result<Void> release(@PathVariable @BizParam(name = "taskId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.PATH) String taskId, @RequestParam @BizParam(name = "workerId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String workerId) {
        externalTaskService.release(taskId, workerId);
        return Result.success();
    }

    @GetMapping
    @BizApi(summary = "list", description = "", tags = { "z-wf" })
    public Result<List<WfExternalTaskView>> list(@RequestParam(required = false) @BizParam(name = "topic", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String topic,
                                                 @RequestParam(required = false)
                                                 @BizParam(name = "pageNum", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.QUERY) Integer pageNum,
                                                 @RequestParam(required = false)
                                                 @BizParam(name = "pageSize", type = BizField.FieldType.INTEGER, description = "", position = BizParam.Position.QUERY) Integer pageSize) {
        return Result.success(externalTaskService.listTasks(topic, pageNum, pageSize));
    }

    @GetMapping("/count")
    @BizApi(summary = "count", description = "", tags = { "z-wf" })
    public Result<Long> count(@RequestParam(required = false) @BizParam(name = "topic", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String topic) {
        return Result.success(externalTaskService.countTasks(topic));
    }

    @GetMapping("/locked")
    @BizApi(summary = "locked", description = "", tags = { "z-wf" })
    public Result<List<WfExternalTaskView>> locked(@RequestParam @BizParam(name = "workerId", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String workerId,
                                                   @RequestParam(required = false)
                                                   @BizParam(name = "topic", type = BizField.FieldType.STRING, description = "", position = BizParam.Position.QUERY) String topic) {
        return Result.success(externalTaskService.listLockedBy(topic, workerId));
    }

    /**
     * 只回摘要而不是整个 {@link WfProcessInstance}。
     *
     * <p>实例实体里带 variables（随业务时长不断膨胀）与 revision 等内部字段，
     * 塞进每次交差的响应里会让响应体随流程跑的时间变大，而 worker 交差后
     * 真正需要的是"我这一步过了没有、整单到哪了"。
     */
    private Map<String, Object> toInstanceView(WfProcessInstance instance) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("processInstanceId", instance.getId());
        view.put("definitionKey", instance.getDefinitionKey());
        view.put("definitionVersion", instance.getDefinitionVersion());
        view.put("businessKey", instance.getBusinessKey());
        view.put("status", instance.getStatus() == null ? null : instance.getStatus().name());
        // 终态判定走状态枚举上的 isTerminal()，实例自身没有这个方法
        view.put("terminal", instance.getStatus() != null && instance.getStatus().isTerminal());
        return view;
    }

    /** 领活请求。 */
    public static class FetchRequest {
        private String topic;
        private String workerId;
        private Integer maxTasks;
        private Long leaseMillis;

        public String getTopic() {
            return topic;
        }

        public void setTopic(String topic) {
            this.topic = topic;
        }

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public Integer getMaxTasks() {
            return maxTasks;
        }

        public void setMaxTasks(Integer maxTasks) {
            this.maxTasks = maxTasks;
        }

        public Long getLeaseMillis() {
            return leaseMillis;
        }

        public void setLeaseMillis(Long leaseMillis) {
            this.leaseMillis = leaseMillis;
        }
    }

    /** 交差请求。 */
    public static class CompleteRequest {
        private String workerId;
        private Map<String, Object> variables;
        private Map<String, Object> localVariables;

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public Map<String, Object> getVariables() {
            return variables;
        }

        public void setVariables(Map<String, Object> variables) {
            this.variables = variables;
        }

        public Map<String, Object> getLocalVariables() {
            return localVariables;
        }

        public void setLocalVariables(Map<String, Object> localVariables) {
            this.localVariables = localVariables;
        }
    }

    /** 优先级修改请求。 */
    public static class PriorityRequest {
        private String workerId;
        private Integer priority;

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public Integer getPriority() {
            return priority;
        }

        public void setPriority(Integer priority) {
            this.priority = priority;
        }
    }

    /** 局部变量写入请求。 */
    public static class LocalVariablesRequest {
        private String workerId;
        private Map<String, Object> variables;

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public Map<String, Object> getVariables() {
            return variables;
        }

        public void setVariables(Map<String, Object> variables) {
            this.variables = variables;
        }
    }

    /**
     * 报错交回请求（第 41 轮）。
     *
 * <p>{@code errorCode} 是<b>必填的</b>：没有它就没有边界事件能捕获，
     * 引擎会直接拒绝这次调用而不是"随便找个边界" ——
     * 后者会让流程走到一条与失败原因无关的分支上，而从外面看完全正常。
 */
    public static class BpmnErrorRequest {
        private String workerId;
        private String errorCode;
        private String errorMessage;
        private Map<String, Object> variables;

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public void setErrorCode(String errorCode) {
            this.errorCode = errorCode;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }

        public Map<String, Object> getVariables() {
            return variables;
        }

        public void setVariables(Map<String, Object> variables) {
            this.variables = variables;
        }
    }

    /** 失败上报请求。 */
    public static class FailRequest {
        private String workerId;
        private String errorMessage;
        private Long retryDelayMillis;

        public String getWorkerId() {
            return workerId;
        }

        public void setWorkerId(String workerId) {
            this.workerId = workerId;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }

        public Long getRetryDelayMillis() {
            return retryDelayMillis;
        }

        public void setRetryDelayMillis(Long retryDelayMillis) {
            this.retryDelayMillis = retryDelayMillis;
        }
    }
}



