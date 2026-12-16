package com.aicall.module.dial.service;

import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.DialLeadMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
public class DialSeedHelper {
    private final DialTaskMapper taskMapper;
    private final DialLeadMapper leadMapper;
    private final BotScriptMapper scriptMapper;
    private final SipLineMapper lineMapper;

    public DialSeedHelper(
            DialTaskMapper taskMapper,
            DialLeadMapper leadMapper,
            BotScriptMapper scriptMapper,
            SipLineMapper lineMapper
    ) {
        this.taskMapper = taskMapper;
        this.leadMapper = leadMapper;
        this.scriptMapper = scriptMapper;
        this.lineMapper = lineMapper;
    }

    public void seedIfEmpty() {
        if (taskMapper.selectCount(null) > 0) return;

        List<BotScript> scripts = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().orderByAsc(BotScript::getId));
        List<SipLine> lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId));
        if (scripts.isEmpty()) return;

        Long s1 = scripts.get(0).getId();
        Long s2 = scripts.size() > 1 ? scripts.get(1).getId() : s1;
        Long l1 = lines.isEmpty() ? null : lines.get(0).getId();
        Long l2 = lines.size() > 1 ? lines.get(1).getId() : l1;

        DialTask t1 = new DialTask();
        t1.setTenantId(1L);
        t1.setOwnerUserId(1L);
        t1.setName("华东高三春季升学邀约-第一批");
        t1.setScriptId(s1);
        t1.setLineId(l1);
        t1.setStatus("paused");
        t1.setConcurrency(2);
        t1.setScheduleJson("{\"start\":\"08:30\",\"end\":\"21:00\"}");
        t1.setRetryJson("{\"maxRetry\":1,\"intervalMin\":30}");
        t1.setTotalCount(6);
        t1.setDoneCount(0);
        t1.setConnectedCount(0);
        t1.setIntentAbCount(0);
        t1.setCreatedAt(LocalDateTime.now().minusHours(2));
        t1.setUpdatedAt(LocalDateTime.now().minusHours(2));
        taskMapper.insert(t1);

        insertLead(t1.getId(), "华东高三名单_1215", "13800138101", "周建国", "高三家长 · 杭州西湖区");
        insertLead(t1.getId(), "华东高三名单_1215", "13800138102", "林雅雯", "高三家长 · 杭州滨江区");
        insertLead(t1.getId(), "华东高三名单_1215", "13800138103", "陈明浩", "高二家长 · 南京鼓楼区");
        insertLead(t1.getId(), "华东高三名单_1215", "13800138104", "王丽华", "高三家长 · 苏州园区");
        insertLead(t1.getId(), "华东高三名单_1215", "13800138105", "赵敏", "应届考生家长 · 无锡");
        // Includes a seeded global blacklisted phone so scheduler blacklist interception can be demonstrated live!
        insertLead(t1.getId(), "华东高三名单_1215", "13900139000", "风控黑名单样本", "黑名单校验样本");

        DialTask t2 = new DialTask();
        t2.setTenantId(1L);
        t2.setOwnerUserId(1L);
        t2.setName("长三角小微企服年报外呼");
        t2.setScriptId(s2);
        t2.setLineId(l2);
        t2.setStatus("paused");
        t2.setConcurrency(2);
        t2.setScheduleJson("{\"start\":\"09:00\",\"end\":\"19:30\"}");
        t2.setRetryJson("{\"maxRetry\":1,\"intervalMin\":30}");
        t2.setTotalCount(3);
        t2.setDoneCount(0);
        t2.setConnectedCount(0);
        t2.setIntentAbCount(0);
        t2.setCreatedAt(LocalDateTime.now().minusHours(1));
        t2.setUpdatedAt(LocalDateTime.now().minusHours(1));
        taskMapper.insert(t2);

        insertLead(t2.getId(), "长三角企服名录_1215", "13900139201", "吴志强", "杭州启明贸易有限公司");
        insertLead(t2.getId(), "长三角企服名录_1215", "13900139202", "郑涛", "宁波海创科技");
        insertLead(t2.getId(), "长三角企服名录_1215", "13900139203", "孙悦", "嘉兴云帆电商");
    }

    private void insertLead(Long taskId, String batchNo, String phone, String name, String company) {
        DialLead l = new DialLead();
        l.setTenantId(1L);
        l.setTaskId(taskId);
        l.setBatchNo(batchNo);
        l.setPhone(phone);
        l.setCustomerName(name);
        l.setVarsJson("{\"name\":\"" + name + "\",\"company\":\"" + company + "\"}");
        l.setStatus("pending");
        l.setRetryCount(0);
        l.setLastCallUuid("");
        l.setCreatedAt(LocalDateTime.now().minusMinutes(30));
        l.setUpdatedAt(LocalDateTime.now().minusMinutes(30));
        leadMapper.insert(l);
    }
}
