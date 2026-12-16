package com.aicall.module.crm.service;

import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.crm.entity.CrmCustomer;
import com.aicall.module.crm.entity.CrmWorkReminder;
import com.aicall.module.crm.mapper.CrmCustomerMapper;
import com.aicall.module.crm.mapper.CrmWorkReminderMapper;
import com.aicall.module.inbound.entity.InboundRoute;
import com.aicall.module.inbound.mapper.InboundRouteMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
public class CrmAndInboundSeedHelper {
    private final CrmCustomerMapper customerMapper;
    private final CrmWorkReminderMapper reminderMapper;
    private final InboundRouteMapper routeMapper;
    private final BotScriptMapper scriptMapper;
    private final SipLineMapper lineMapper;

    public CrmAndInboundSeedHelper(
            CrmCustomerMapper customerMapper,
            CrmWorkReminderMapper reminderMapper,
            InboundRouteMapper routeMapper,
            BotScriptMapper scriptMapper,
            SipLineMapper lineMapper
    ) {
        this.customerMapper = customerMapper;
        this.reminderMapper = reminderMapper;
        this.routeMapper = routeMapper;
        this.scriptMapper = scriptMapper;
        this.lineMapper = lineMapper;
    }

    public void seedIfEmpty() {
        LocalDateTime now = LocalDateTime.now();
        if (customerMapper.selectCount(null) == 0) {
            CrmCustomer c1 = insertCustomer(1L, "周建国", "13800138101", "A类(较强)", "XYT86100-本科招生-成熟",
                    "[\"高三家长\",\"约定加微信\",\"重点跟进\"]", "following", "", now.plusHours(2), now.minusMinutes(45));
            CrmCustomer c2 = insertCustomer(1L, "林雅雯", "13800138102", "A类(较强)", "XYT86100-本科招生-成熟",
                    "[\"咨询费用\",\"索要资料\"]", "following", "", now.plusHours(5), now.minusHours(2));
            insertCustomer(1L, "陈明浩", "13800138103", "B类(一般)", "XYT86100-本科招生-成熟",
                    "[\"高二家长\",\"先发资料\"]", "following", "", now.plusDays(1), now.minusHours(5));

            // Customer Sea pool (owner_user_id = NULL, status = 'sea')
            insertCustomer(null, "吴志强", "13900139201", "A类(较强)", "QY204-财税代理记账-高频版",
                    "[\"小微企业\",\"年报需求\"]", "sea", "AI高意向自动入池", null, now.minusHours(1));
            insertCustomer(null, "郑涛", "13900139202", "B类(一般)", "QY204-财税代理记账-高频版",
                    "[\"关注报价\"]", "sea", "超过 24 小时未跟进自动回收", null, now.minusHours(6));
            insertCustomer(null, "孙悦", "13900139203", "A类(较强)", "XYT86100-本科招生-成熟",
                    "[\"高三家长\",\"主动索要微信\"]", "sea", "AI高意向自动入池", null, now.minusMinutes(25));

            if (reminderMapper.selectCount(null) == 0) {
                insertReminder(1L, c1.getId(), "", "回访周建国家长（发送本科志愿指南并确认一对一评估时间）", now.plusHours(2), "pending");
                insertReminder(1L, c2.getId(), "", "添加林雅雯企业微信并发送春季收费明细表", now.plusHours(5), "pending");
            }
        }

        if (routeMapper.selectCount(null) == 0) {
            List<BotScript> scripts = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().orderByAsc(BotScript::getId));
            List<SipLine> lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId));
            Long s1 = scripts.isEmpty() ? null : scripts.get(0).getId();
            Long s2 = scripts.size() > 1 ? scripts.get(1).getId() : s1;
            Long l1 = lines.isEmpty() ? null : lines.get(0).getId();
            Long l2 = lines.size() > 1 ? lines.get(1).getId() : l1;

            insertRoute(l1, "0571-88902410", s1, "本科资深顾问组", 1);
            insertRoute(l2, "400-820-6192", s2, "企服咨询坐席组", 1);
        }
    }

    private CrmCustomer insertCustomer(
            Long ownerUserId, String name, String phone, String grade, String source,
            String tagsJson, String status, String seaReason, LocalDateTime nextFollow, LocalDateTime lastCall
    ) {
        LocalDateTime now = LocalDateTime.now();
        CrmCustomer c = new CrmCustomer();
        c.setTenantId(1L);
        c.setOwnerUserId(ownerUserId);
        c.setName(name);
        c.setPhone(phone);
        c.setGrade(grade);
        c.setSource(source);
        c.setTagsJson(tagsJson);
        c.setStatus(status);
        c.setSeaReason(seaReason);
        c.setNextFollowAt(nextFollow);
        c.setLastCallAt(lastCall);
        c.setCreatedAt(now.minusHours(3));
        c.setUpdatedAt(now.minusMinutes(20));
        customerMapper.insert(c);
        return c;
    }

    private void insertReminder(Long ownerUserId, Long customerId, String callUuid, String title, LocalDateTime remindAt, String status) {
        CrmWorkReminder r = new CrmWorkReminder();
        r.setTenantId(1L);
        r.setOwnerUserId(ownerUserId);
        r.setCustomerId(customerId);
        r.setCallUuid(callUuid);
        r.setTitle(title);
        r.setRemindAt(remindAt);
        r.setStatus(status);
        r.setCreatedAt(LocalDateTime.now().minusMinutes(30));
        reminderMapper.insert(r);
    }

    private void insertRoute(Long lineId, String calleePattern, Long scriptId, String transferTarget, int enabled) {
        InboundRoute r = new InboundRoute();
        r.setTenantId(1L);
        r.setLineId(lineId);
        r.setCalleePattern(calleePattern);
        r.setScriptId(scriptId);
        r.setTransferTarget(transferTarget);
        r.setEnabled(enabled);
        r.setCreatedAt(LocalDateTime.now().minusDays(1));
        routeMapper.insert(r);
    }
}
