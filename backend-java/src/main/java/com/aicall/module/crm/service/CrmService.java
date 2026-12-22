package com.aicall.module.crm.service;

import com.aicall.common.BizException;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.crm.entity.CrmCustomer;
import com.aicall.module.crm.entity.CrmWorkReminder;
import com.aicall.module.crm.mapper.CrmCustomerMapper;
import com.aicall.module.crm.mapper.CrmWorkReminderMapper;
import com.aicall.module.integration.service.PushIntegrationService;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class CrmService {
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern PHONE_CLEAN = Pattern.compile("[^0-9+]");

    private final CrmCustomerMapper customerMapper;
    private final CrmWorkReminderMapper reminderMapper;
    private final PushIntegrationService pushIntegrationService;
    private final AuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public CrmService(
            CrmCustomerMapper customerMapper,
            CrmWorkReminderMapper reminderMapper,
            PushIntegrationService pushIntegrationService,
            AuditLogService auditLogService,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper
    ) {
        this.customerMapper = customerMapper;
        this.reminderMapper = reminderMapper;
        this.pushIntegrationService = pushIntegrationService;
        this.auditLogService = auditLogService;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    // ==================== My Customers ====================

    public List<Map<String, Object>> listMyCustomers(AuthUser user, String q, String grade, String status) {
        LambdaQueryWrapper<CrmCustomer> qw = new LambdaQueryWrapper<CrmCustomer>()
                .eq(CrmCustomer::getTenantId, user.tenantId())
                .ne(CrmCustomer::getStatus, "sea")
                .isNotNull(CrmCustomer::getOwnerUserId)
                .orderByDesc(CrmCustomer::getUpdatedAt)
                .orderByDesc(CrmCustomer::getId);
        if (!user.isAdmin()) {
            qw.eq(CrmCustomer::getOwnerUserId, user.id());
        }
        if (grade != null && !grade.isBlank()) {
            qw.likeRight(CrmCustomer::getGrade, grade.trim());
        }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            qw.eq(CrmCustomer::getStatus, status.trim());
        }
        if (q != null && !q.isBlank()) {
            String t = q.trim();
            qw.and(w -> w.like(CrmCustomer::getName, t).or().like(CrmCustomer::getPhone, t).or().like(CrmCustomer::getSource, t));
        }
        qw.last("LIMIT 200");
        return customerMapper.selectList(qw).stream().map(this::toCustomerView).toList();
    }

    @Transactional
    public Map<String, Object> createCustomer(AuthUser user, Map<String, Object> body) {
        String name = str(body.get("name"), "");
        String phone = PHONE_CLEAN.matcher(str(body.get("phone"), "")).replaceAll("");
        if (name.isEmpty() || name.length() > 64) {
            throw new BizException(422, "客户姓名不能为空且不超过 64 字符");
        }
        if (phone.length() < 5 || phone.length() > 20) {
            throw new BizException(422, "请输入有效联系方式");
        }
        long dup = customerMapper.selectCount(new LambdaQueryWrapper<CrmCustomer>()
                .eq(CrmCustomer::getTenantId, user.tenantId())
                .eq(CrmCustomer::getPhone, phone));
        if (dup > 0) {
            throw new BizException(409, "该号码客户档案已存在（请在我的客户或公海查看）");
        }

        LocalDateTime now = LocalDateTime.now();
        CrmCustomer c = new CrmCustomer();
        c.setTenantId(user.tenantId());
        c.setOwnerUserId(user.id());
        c.setName(name);
        c.setPhone(phone);
        c.setGrade(truncate(str(body.get("grade"), "B类(一般)"), 32));
        c.setSource(truncate(str(body.get("source"), "人工录入"), 64));
        c.setTagsJson(toJson(extractTags(body.get("tags"))));
        c.setStatus(normalizeStatus(str(body.get("status"), "following")));
        c.setSeaReason("");
        c.setNextFollowAt(parseDateTime(body.get("nextFollowAt")));
        c.setLastCallAt(now);
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        try {
            customerMapper.insert(c);
        } catch (DataIntegrityViolationException dupEx) {
            throw new BizException(409, "该号码客户档案已存在（请在我的客户或公海查看）");
        }

        if (c.getNextFollowAt() != null) {
            String remindTitle = str(body.get("followNote"), "");
            createReminderInternal(user.tenantId(), user.id(), c.getId(), "",
                    remindTitle.isEmpty() ? ("客户跟进：" + c.getName() + "（" + c.getPhone() + "）") : remindTitle,
                    c.getNextFollowAt());
        }
        auditLogService.record(user.tenantId(), user.username(), "CRM_CUSTOMER_CREATE", "crm_customer", String.valueOf(c.getId()),
                "新建客户档案 " + name + " (" + phone + ")");
        return toCustomerView(c);
    }

    @Transactional
    public Map<String, Object> updateCustomer(AuthUser user, Long id, Map<String, Object> body) {
        CrmCustomer c = requireCustomerOwnerOrAdmin(user, id);
        if ("sea".equals(c.getStatus()) || c.getOwnerUserId() == null) {
            throw new BizException(422, "公海客户请先领取至名下后再编辑跟进");
        }
        // An explicit conditional update instead of updateById. updateById leaves null fields out of the SET clause,
        // so a follow-up time that was cleared (nextFollowAt = null) silently stayed as it was; and the conditions
        // keep a customer that was released to the sea since the read above from being written back under a name
        LambdaUpdateWrapper<CrmCustomer> uw = new LambdaUpdateWrapper<CrmCustomer>()
                .eq(CrmCustomer::getId, id)
                .eq(CrmCustomer::getTenantId, user.tenantId())
                .ne(CrmCustomer::getStatus, "sea")
                .isNotNull(CrmCustomer::getOwnerUserId)
                .set(CrmCustomer::getUpdatedAt, LocalDateTime.now());
        if (!user.isAdmin()) {
            uw.eq(CrmCustomer::getOwnerUserId, user.id());
        }
        if (body.containsKey("name")) {
            String name = str(body.get("name"), "");
            if (name.isEmpty() || name.length() > 64) throw new BizException(422, "客户姓名长度非法");
            uw.set(CrmCustomer::getName, name);
        }
        if (body.containsKey("grade")) {
            uw.set(CrmCustomer::getGrade, truncate(str(body.get("grade"), c.getGrade()), 32));
        }
        if (body.containsKey("status")) {
            uw.set(CrmCustomer::getStatus, normalizeStatus(str(body.get("status"), c.getStatus())));
        }
        if (body.containsKey("tags")) {
            uw.set(CrmCustomer::getTagsJson, toJson(extractTags(body.get("tags"))));
        }
        if (body.containsKey("nextFollowAt")) {
            uw.set(CrmCustomer::getNextFollowAt, parseDateTime(body.get("nextFollowAt")));
        }
        if (customerMapper.update(null, uw) == 0) {
            throw new BizException(409, "客户状态已变更，请刷新后重试");
        }
        c = customerMapper.selectById(id);

        String followNote = str(body.get("followNote"), "");
        if (!followNote.isEmpty() || (body.containsKey("createReminder") && Boolean.TRUE.equals(body.get("createReminder")))) {
            LocalDateTime remindAt = c.getNextFollowAt() != null ? c.getNextFollowAt() : LocalDateTime.now().plusHours(2);
            String title = followNote.isEmpty()
                    ? ("客户回访：" + c.getName() + "（" + c.getPhone() + "）")
                    : (c.getName() + " · " + followNote);
            createReminderInternal(user.tenantId(), user.id(), c.getId(), "", title, remindAt);
        }
        return toCustomerView(c);
    }

    @Transactional
    public Map<String, Object> releaseToSea(AuthUser user, Long id, String reason) {
        CrmCustomer c = requireCustomerOwnerOrAdmin(user, id);
        String cleanReason = truncate(reason == null || reason.isBlank() ? "坐席主动释放回公海" : reason.trim(), 128);
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbcTemplate.update(
                "UPDATE crm_customer SET owner_user_id = NULL, status = 'sea', sea_reason = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND status <> 'sea'",
                cleanReason, now, id, user.tenantId()
        );
        if (updated == 0) {
            throw new BizException(409, "该客户已在公海中或状态已变更");
        }
        // Clear pending reminders tied to released customer so former owner no longer sees stale private customer info
        jdbcTemplate.update(
                "DELETE FROM crm_work_reminder WHERE tenant_id = ? AND customer_id = ? AND status = 'pending'",
                user.tenantId(), id
        );
        auditLogService.record(user.tenantId(), user.username(), "CRM_CUSTOMER_RELEASE", "crm_customer", String.valueOf(id),
                "释放客户 " + c.getName() + " 回公海");

        Map<String, Object> memberInfo = Map.of(
                "id", c.getId(),
                "mobile", c.getPhone(),
                "name", c.getName(),
                "grade", c.getGrade() == null ? "" : c.getGrade()
        );
        notifyCrmMoveAfterCommit(user.tenantId(), user.id(), Map.of(
                "action", "CRM_MOVE_NOTIFY",
                "moveType", "RELEASE_TO_SEA",
                "customerId", c.getId(),
                "customerName", c.getName(),
                "phone", c.getPhone(),
                "grade", c.getGrade() == null ? "" : c.getGrade(),
                "member_info", memberInfo,
                "operator", user.username(),
                "reason", cleanReason,
                "occurredAt", now.toString()
        ));
        return Map.of("released", true, "id", id);
    }

    @Transactional
    public void deleteCustomer(AuthUser user, Long id) {
        CrmCustomer c = requireCustomerOwnerOrAdmin(user, id);
        reminderMapper.delete(new LambdaQueryWrapper<CrmWorkReminder>()
                .eq(CrmWorkReminder::getTenantId, user.tenantId())
                .eq(CrmWorkReminder::getCustomerId, id));
        customerMapper.deleteById(id);
        auditLogService.record(user.tenantId(), user.username(), "CRM_CUSTOMER_DELETE", "crm_customer", String.valueOf(id),
                "删除客户档案 " + c.getName());
    }

    // ==================== Customer Sea ====================

    public List<Map<String, Object>> listSeaCustomers(AuthUser user, String q, String grade) {
        LambdaQueryWrapper<CrmCustomer> qw = new LambdaQueryWrapper<CrmCustomer>()
                .eq(CrmCustomer::getTenantId, user.tenantId())
                .eq(CrmCustomer::getStatus, "sea")
                .isNull(CrmCustomer::getOwnerUserId)
                .orderByDesc(CrmCustomer::getUpdatedAt)
                .orderByDesc(CrmCustomer::getId);
        if (grade != null && !grade.isBlank()) {
            qw.likeRight(CrmCustomer::getGrade, grade.trim());
        }
        if (q != null && !q.isBlank()) {
            String t = q.trim();
            qw.and(w -> w.like(CrmCustomer::getName, t).or().like(CrmCustomer::getPhone, t).or().like(CrmCustomer::getSource, t));
        }
        qw.last("LIMIT 200");
        return customerMapper.selectList(qw).stream().map(this::toCustomerView).toList();
    }

    /**
     * Concurrency-safe atomic claim from Customer Sea: prevents two agents claiming the same customer simultaneously.
     */
    @Transactional
    public Map<String, Object> claimFromSea(AuthUser user, Long id) {
        LocalDateTime now = LocalDateTime.now();
        int claimed = jdbcTemplate.update(
                "UPDATE crm_customer SET owner_user_id = ?, status = 'following', sea_reason = '', next_follow_at = ?, updated_at = ? "
                        + "WHERE id = ? AND tenant_id = ? AND status = 'sea' AND owner_user_id IS NULL",
                user.id(), now.plusHours(4), now, id, user.tenantId()
        );
        if (claimed == 0) {
            throw new BizException(409, "手慢一步，该公海客户已被其他坐席领取或不存在");
        }
        CrmCustomer c = customerMapper.selectById(id);
        createReminderInternal(user.tenantId(), user.id(), id, "",
                "公海新领客户首次回访：" + (c != null ? c.getName() + "（" + c.getPhone() + "）" : "#" + id),
                now.plusHours(4));
        auditLogService.record(user.tenantId(), user.username(), "CRM_SEA_CLAIM", "crm_customer", String.valueOf(id),
                "从公海领取客户 " + (c != null ? c.getName() : String.valueOf(id)));

        if (c != null) {
            Map<String, Object> memberInfo = Map.of(
                    "id", c.getId(),
                    "mobile", c.getPhone(),
                    "name", c.getName(),
                    "grade", c.getGrade() == null ? "" : c.getGrade()
            );
            notifyCrmMoveAfterCommit(user.tenantId(), user.id(), Map.of(
                    "action", "CRM_MOVE_NOTIFY",
                    "moveType", "CLAIM_FROM_SEA",
                    "customerId", c.getId(),
                    "customerName", c.getName(),
                    "phone", c.getPhone(),
                    "grade", c.getGrade() == null ? "" : c.getGrade(),
                    "member_info", memberInfo,
                    "operator", user.username(),
                    "occurredAt", now.toString()
            ));
        }
        return c != null ? toCustomerView(c) : Map.of("id", id, "claimed", true);
    }

    // ==================== Work Reminders ====================

    public List<Map<String, Object>> listReminders(AuthUser user, String status) {
        LambdaQueryWrapper<CrmWorkReminder> qw = new LambdaQueryWrapper<CrmWorkReminder>()
                .eq(CrmWorkReminder::getTenantId, user.tenantId())
                .eq(CrmWorkReminder::getOwnerUserId, user.id())
                .orderByAsc(CrmWorkReminder::getStatus)
                .orderByAsc(CrmWorkReminder::getRemindAt)
                .orderByDesc(CrmWorkReminder::getId);
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            qw.eq(CrmWorkReminder::getStatus, status.trim());
        }
        qw.last("LIMIT 200");
        List<CrmWorkReminder> rows = reminderMapper.selectList(qw);
        Map<Long, CrmCustomer> custMap = new HashMap<>();
        List<Long> cids = rows.stream().map(CrmWorkReminder::getCustomerId).filter(Objects::nonNull).distinct().toList();
        if (!cids.isEmpty()) {
            customerMapper.selectList(new LambdaQueryWrapper<CrmCustomer>().in(CrmCustomer::getId, cids))
                    .forEach(c -> custMap.put(c.getId(), c));
        }
        return rows.stream().map(r -> toReminderView(r, custMap.get(r.getCustomerId()))).toList();
    }

    @Transactional
    public Map<String, Object> createReminder(AuthUser user, Map<String, Object> body) {
        String title = str(body.get("title"), "");
        if (title.isEmpty() || title.length() > 128) {
            throw new BizException(422, "提醒事项标题不能为空且不超过 128 字");
        }
        Long customerId = toLong(body.get("customerId"));
        CrmCustomer customer = null;
        if (customerId != null) {
            customer = customerMapper.selectById(customerId);
            if (customer == null || !Objects.equals(customer.getTenantId(), user.tenantId())) {
                throw new BizException(404, "关联客户不存在");
            }
            if (!user.isAdmin() && !Objects.equals(customer.getOwnerUserId(), user.id())) {
                throw new BizException(403, "无权为他人客户创建工作提醒");
            }
        }
        String callUuid = truncate(str(body.get("callUuid"), ""), 64);
        LocalDateTime remindAt = parseDateTime(body.get("remindAt"));
        if (remindAt == null) remindAt = LocalDateTime.now().plusHours(2);

        CrmWorkReminder r = createReminderInternal(user.tenantId(), user.id(), customerId, callUuid, title, remindAt);
        return toReminderView(r, customer);
    }

    public Map<String, Object> setReminderStatus(AuthUser user, Long id, String status) {
        CrmWorkReminder r = requireReminderOwnerOrAdmin(user, id);
        String target = "done".equalsIgnoreCase(status) ? "done" : "pending";
        jdbcTemplate.update("UPDATE crm_work_reminder SET status = ? WHERE id = ? AND tenant_id = ?",
                target, id, user.tenantId());
        r.setStatus(target);
        CrmCustomer cust = r.getCustomerId() != null ? customerMapper.selectById(r.getCustomerId()) : null;
        return toReminderView(r, cust);
    }

    public void deleteReminder(AuthUser user, Long id) {
        requireReminderOwnerOrAdmin(user, id);
        reminderMapper.deleteById(id);
    }

    // ==================== Helpers ====================

    /**
     * Tells the outside that a customer moved once the move is committed. Sent from inside the transaction it was
     * still reported when the transaction rolled back, so the customer never moved as far as the CRM on the other
     * end was told. Without an open transaction there is nothing to wait for.
     */
    private void notifyCrmMoveAfterCommit(Long tenantId, Long userId, Map<String, Object> payload) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            pushIntegrationService.dispatchCrmMoveAsync(tenantId, userId, payload);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                pushIntegrationService.dispatchCrmMoveAsync(tenantId, userId, payload);
            }
        });
    }

    private CrmWorkReminder createReminderInternal(
            Long tenantId, Long ownerUserId, Long customerId, String callUuid, String title, LocalDateTime remindAt
    ) {
        CrmWorkReminder r = new CrmWorkReminder();
        r.setTenantId(tenantId);
        r.setOwnerUserId(ownerUserId);
        r.setCustomerId(customerId);
        r.setCallUuid(truncate(callUuid, 64));
        r.setTitle(truncate(title, 128));
        r.setRemindAt(remindAt != null ? remindAt : LocalDateTime.now().plusHours(2));
        r.setStatus("pending");
        r.setCreatedAt(LocalDateTime.now());
        reminderMapper.insert(r);
        return r;
    }

    private CrmCustomer requireCustomerOwnerOrAdmin(AuthUser user, Long id) {
        CrmCustomer c = customerMapper.selectById(id);
        if (c == null || !Objects.equals(c.getTenantId(), user.tenantId())) {
            throw new BizException(404, "客户档案不存在");
        }
        if (!user.isAdmin() && !Objects.equals(c.getOwnerUserId(), user.id())) {
            throw new BizException(403, "无权操作他人名下客户");
        }
        return c;
    }

    private CrmWorkReminder requireReminderOwnerOrAdmin(AuthUser user, Long id) {
        CrmWorkReminder r = reminderMapper.selectById(id);
        if (r == null || !Objects.equals(r.getTenantId(), user.tenantId())) {
            throw new BizException(404, "工作提醒不存在");
        }
        if (!user.isAdmin() && !Objects.equals(r.getOwnerUserId(), user.id())) {
            throw new BizException(403, "无权操作他人工作提醒");
        }
        return r;
    }

    private Map<String, Object> toCustomerView(CrmCustomer c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("ownerUserId", c.getOwnerUserId());
        m.put("name", c.getName());
        m.put("phone", c.getPhone());
        m.put("grade", c.getGrade());
        m.put("source", c.getSource());
        m.put("tags", parseTags(c.getTagsJson()));
        m.put("status", c.getStatus());
        m.put("statusLabel", statusLabel(c.getStatus()));
        m.put("seaReason", c.getSeaReason() == null ? "" : c.getSeaReason());
        m.put("nextFollowAt", c.getNextFollowAt() != null ? c.getNextFollowAt().format(DT_FMT) : "");
        m.put("lastCallAt", c.getLastCallAt() != null ? c.getLastCallAt().format(DT_FMT) : "");
        m.put("createdAt", c.getCreatedAt() != null ? c.getCreatedAt().format(DT_FMT) : "");
        return m;
    }

    private Map<String, Object> toReminderView(CrmWorkReminder r, CrmCustomer cust) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("customerId", r.getCustomerId());
        m.put("customerName", cust != null ? cust.getName() : "");
        m.put("customerPhone", cust != null ? cust.getPhone() : "");
        m.put("callUuid", r.getCallUuid() == null ? "" : r.getCallUuid());
        m.put("title", r.getTitle());
        m.put("remindAt", r.getRemindAt() != null ? r.getRemindAt().format(DT_FMT) : "");
        m.put("overdue", "pending".equals(r.getStatus()) && r.getRemindAt() != null && r.getRemindAt().isBefore(LocalDateTime.now()));
        m.put("status", r.getStatus());
        m.put("createdAt", r.getCreatedAt() != null ? r.getCreatedAt().format(DT_FMT) : "");
        return m;
    }

    private String statusLabel(String st) {
        return switch (st == null ? "" : st) {
            case "converted" -> "已成交";
            case "invalid" -> "暂不跟进";
            case "sea" -> "公海待领";
            default -> "跟进中";
        };
    }

    private String normalizeStatus(String st) {
        if ("converted".equals(st) || "invalid".equals(st) || "following".equals(st)) return st;
        return "following";
    }

    private List<String> extractTags(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                String s = str(item, "");
                if (!s.isEmpty() && !out.contains(s) && out.size() < 10) out.add(truncate(s, 24));
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String p : s.split("[,，\\s]+")) {
                String t = p.trim();
                if (!t.isEmpty() && !out.contains(t) && out.size() < 10) out.add(truncate(t, 24));
            }
        }
        return out;
    }

    private List<String> parseTags(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private LocalDateTime parseDateTime(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        try {
            if (s.length() == 16) return LocalDateTime.parse(s.replace(' ', 'T') + ":00");
            if (s.length() == 19) return LocalDateTime.parse(s.replace(' ', 'T'));
            return LocalDateTime.parse(s);
        } catch (Exception e) {
            throw new BizException(422, "时间格式非法，请使用 yyyy-MM-dd HH:mm 格式");
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(v).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
