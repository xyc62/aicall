package com.aicall.module.bot.service;

import com.aicall.module.bot.entity.*;
import com.aicall.module.bot.mapper.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;

@Component
public class BotSeedHelper {
    private final BotGroupMapper groupMapper;
    private final BotScriptMapper scriptMapper;
    private final BotScriptRevisionMapper revisionMapper;
    private final BotKnowledgeMapper knowledgeMapper;
    private final BotSemanticLabelMapper labelMapper;
    private final ScriptGraphCompiler compiler;
    private final ObjectMapper objectMapper;

    public BotSeedHelper(
            BotGroupMapper groupMapper,
            BotScriptMapper scriptMapper,
            BotScriptRevisionMapper revisionMapper,
            BotKnowledgeMapper knowledgeMapper,
            BotSemanticLabelMapper labelMapper,
            ScriptGraphCompiler compiler,
            ObjectMapper objectMapper
    ) {
        this.groupMapper = groupMapper;
        this.scriptMapper = scriptMapper;
        this.revisionMapper = revisionMapper;
        this.knowledgeMapper = knowledgeMapper;
        this.labelMapper = labelMapper;
        this.compiler = compiler;
        this.objectMapper = objectMapper;
    }

    public void seedIfEmpty() {
        seedSemanticLabels();
        if (scriptMapper.selectCount(null) > 0) return;

        BotGroup g1 = insertGroup("教育招生话术", 1);
        BotGroup g2 = insertGroup("企业服务拓客", 2);

        BotScript s1 = new BotScript();
        s1.setTenantId(1L);
        s1.setGroupId(g1.getId());
        s1.setOwnerUserId(1L);
        s1.setName("XYT86100-本科招生-成熟");
        s1.setCategory("pro");
        s1.setStatus("online");
        s1.setEnabled(1);
        s1.setIndustry("教育类");
        s1.setSubIndustry("本科招生");
        s1.setDescription("面向高二高三家长与应届考生的春季升学规划邀约话术，含微信转化、知识库穿插与挽回闭环。");
        s1.setNeedsReload(0);
        s1.setCreatedAt(LocalDateTime.now().minusDays(3));
        s1.setUpdatedAt(LocalDateTime.now().minusHours(2));
        scriptMapper.insert(s1);

        BotScriptRevision rev1 = new BotScriptRevision();
        rev1.setScriptId(s1.getId());
        rev1.setVersionNo(1);
        rev1.setFlowsJson(toJson(buildRichEducationFlows()));
        rev1.setSettingsJson(toJson(buildRichSettings()));
        rev1.setAfterCallJson(toJson(buildRichAfterCallRules()));
        rev1.setCompiledHash("");
        rev1.setCreatedBy("seed");
        rev1.setCreatedAt(LocalDateTime.now().minusHours(2));
        revisionMapper.insert(rev1);

        List<BotKnowledge> kbs = seedEducationKnowledge(s1.getId());
        List<BotSemanticLabel> labels = labelMapper.selectList(null);
        ScriptGraphCompiler.CompileResult compiled = compiler.compile(s1, rev1, kbs, labels);
        rev1.setCompiledHash(compiled.compiledHash());
        revisionMapper.updateById(rev1);
        s1.setPublishedRevId(rev1.getId());
        scriptMapper.updateById(s1);

        // Second script
        BotScript s2 = new BotScript();
        s2.setTenantId(1L);
        s2.setGroupId(g2.getId());
        s2.setOwnerUserId(1L);
        s2.setName("QY204-财税代理记账-高频版");
        s2.setCategory("pro");
        s2.setStatus("online");
        s2.setEnabled(0);
        s2.setIndustry("企业服务");
        s2.setSubIndustry("代理记账");
        s2.setDescription("针对小微企业主年报与代理记账需求筛查，支持税筹问答打断与转人工。");
        s2.setNeedsReload(0);
        s2.setCreatedAt(LocalDateTime.now().minusDays(2));
        s2.setUpdatedAt(LocalDateTime.now().minusHours(6));
        scriptMapper.insert(s2);

        BotScriptRevision rev2 = new BotScriptRevision();
        rev2.setScriptId(s2.getId());
        rev2.setVersionNo(1);
        rev2.setFlowsJson(toJson(buildTaxFlows()));
        rev2.setSettingsJson(toJson(buildRichSettings()));
        rev2.setAfterCallJson(toJson(buildRichAfterCallRules()));
        rev2.setCompiledHash("");
        rev2.setCreatedBy("seed");
        rev2.setCreatedAt(LocalDateTime.now().minusHours(6));
        revisionMapper.insert(rev2);
        ScriptGraphCompiler.CompileResult c2 = compiler.compile(s2, rev2, List.of(), labels);
        rev2.setCompiledHash(c2.compiledHash());
        revisionMapper.updateById(rev2);
        s2.setPublishedRevId(rev2.getId());
        scriptMapper.updateById(s2);
    }

    private void seedSemanticLabels() {
        if (labelMapper.selectCount(null) > 0) return;
        insertLabel("高三/升学核心对象", "高三,高二,高考,志愿,本科,升学", 128);
        insertLabel("明确加微意向", "加微信,发微信,加你,发资料,加我吧", 94);
        insertLabel("价格敏感询问", "多少钱,学费,费用,收费,贵不贵,优惠", 67);
        insertLabel("异议或暂不需要", "不需要,不用了,已经报了,考虑一下,没兴趣", 43);
    }

    private void insertLabel(String name, String keys, int hits) {
        BotSemanticLabel l = new BotSemanticLabel();
        l.setTenantId(1L);
        l.setName(name);
        l.setKeysText(keys);
        l.setHits(hits);
        l.setUpdatedAt(LocalDateTime.now());
        labelMapper.insert(l);
    }

    private BotGroup insertGroup(String name, int sort) {
        BotGroup g = new BotGroup();
        g.setTenantId(1L);
        g.setName(name);
        g.setSortOrder(sort);
        g.setCreatedAt(LocalDateTime.now());
        groupMapper.insert(g);
        return g;
    }

    private List<BotKnowledge> seedEducationKnowledge(Long scriptId) {
        List<BotKnowledge> out = new ArrayList<>();
        out.add(insertKb(scriptId, "价格与优惠", "学费与收费标准", "业务问题", "价格咨询", true,
                "多少钱,学费,收费,费用,价格,贵不贵", "single", null, "wait", "", true, true, "B类(一般)", false,
                "我们的升学评估和春季志愿规划指南是免费发给家长的，如果您后期需要一对一志愿填报指导，会根据省份和目标院校透明报价。"));
        out.add(insertKb(scriptId, "业务核心问题", "资料是否免费及发送方式", "业务问题", "资料领取", false,
                "免费吗,怎么发,发什么,电子版,指南", "single", null, "wait", "", true, true, "A类(较强)", false,
                "电子版《2026本科志愿规划指南》完全免费，加您微信后 3 分钟内直接发送，方便您和孩子一起看。"));
        out.add(insertKb(scriptId, "业务核心问题", "机构地址与线下预约", "业务问题", "到校咨询", false,
                "在哪,地址,校区,线下,怎么去", "multi", 26001L, "wait", "", true, true, "A类(较强)", false,
                "我们在杭州文三路和滨江都有线下规划中心，支持周末免费预约升学老师面对面评估。"));
        out.add(insertKb(scriptId, "拒绝与异议", "不要再打电话/风控退订", "一般问题", "风控退订", true,
                "别再打了,不要再打,退订,拉黑,投诉", "single", null, "hangup", "", false, true, "E类(需再次跟进)", true,
                "非常抱歉打扰到您，我马上为您登记免打扰，祝您生活愉快，再见！"));
        return out;
    }

    private BotKnowledge insertKb(
            Long scriptId, String groupName, String title, String kbType, String tag, boolean highPriority,
            String keys, String answerType, Long multiFlowId, String jumpType, String jumpTarget,
            boolean followMain, boolean setGrade, String grade, boolean joinBlack, String voiceText
    ) {
        BotKnowledge kb = new BotKnowledge();
        kb.setTenantId(1L);
        kb.setScriptId(scriptId);
        kb.setGroupName(groupName);
        kb.setTitle(title);
        kb.setKbType(kbType);
        kb.setTag(tag);
        kb.setHighPriority(highPriority ? 1 : 0);
        kb.setKeysText(keys);
        kb.setAskText("");
        kb.setAnswerType(answerType);
        kb.setMultiFlowId(multiFlowId);
        kb.setJumpType(jumpType);
        kb.setJumpTarget(jumpTarget);
        kb.setFollowMain(followMain ? 1 : 0);
        kb.setSetGrade(setGrade ? 1 : 0);
        kb.setGrade(grade);
        kb.setJoinBlack(joinBlack ? 1 : 0);
        kb.setVoicesJson(toJson(List.of(Map.of("text", voiceText, "desc", "标准主回复", "recorded", true))));
        kb.setExtraJson(toJson(Map.of("isRecord", 1, "multiTurn", "multi".equals(answerType), "continuousPlayNum", 0)));
        kb.setUpdatedAt(LocalDateTime.now());
        knowledgeMapper.insert(kb);
        return kb;
    }

    private Map<String, Object> buildRichEducationFlows() {
        // Main flow 1: 开场白 (id=25778)
        Map<String, Object> n1 = node(97640L, "开场白", "开场触达", 101, 340, 28,
                "喂您好！这边是新远通升学规划中心，看到您之前关注过本科升学政策，请问家里孩子今年是高三还是高二呀？",
                true, 3, 25, false, "C类(很少)", List.of(
                        branch(1, "拒绝", "SYS_REFUSE", "拒绝", true, false, "不需要,不用了,挂了,忙着呢,别打,没兴趣,不需要谢谢", 97641L),
                        branch(2, "否定", "SYS_DENY", "否定", true, false, "不是,没有,没孩子,搞错了,还没上高中", 97641L),
                        branch(3, "肯定", "SYS_ACCEPT", "肯定", true, false, "是的,高三,高二,对,嗯,好,可以,想了解", 97642L),
                        branch(4, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 97643L),
                        branch(5, "不是微信", null, "默认", true, true, "不是微信,没绑定微信,换个号加", 97644L)
                ));
        Map<String, Object> n2 = jumpNode(97641L, "挽回跳转", "初次拒绝", 60, 290,
                "好的理解您现在比较忙，不过今年本科批次改革变化挺大的，我发份免费电子资料您有空看就行。",
                "specified", 25780L, "异议挽回", false, "D类(需筛选)");
        Map<String, Object> n3 = node(97642L, "微信邀约", "意向推进", 101, 340, 290,
                "太好了！今年新高考志愿规则有更新，咱们整理了一份《本科升学避坑指南》，我直接加您当前这个手机号的微信发过去，您看可以吗？",
                true, 3, 25, true, "B类(一般)", List.of(
                        branch(11, "同意加微", "SYS_ACCEPT", "肯定", true, false, "可以,好,加吧,行,发我,加微信,没问题", 97645L),
                        branch(12, "不是微信", null, "默认", true, true, "不是微信,换个号,加不了", 97644L),
                        branch(13, "拒绝", "SYS_REFUSE", "拒绝", true, false, "不用,算了,别加,不需要", 97641L),
                        branch(14, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 97645L)
                ));
        Map<String, Object> n4 = node(97643L, "未识别澄清", "兜底引导", 101, 640, 290,
                "不好意思刚刚信号有点杂音，请问孩子今年是准备参加高考吗？我们有免费的志愿填报指南可以发给您。",
                true, 3, 25, false, "C类(很少)", List.of(
                        branch(21, "肯定", "SYS_ACCEPT", "肯定", true, false, "是的,高三,高二,可以,发吧,嗯", 97642L),
                        branch(22, "拒绝", "SYS_REFUSE", "拒绝", true, false, "不需要,不是,挂了,不用了", 97646L),
                        branch(23, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 97646L)
                ));
        Map<String, Object> n5 = node(97644L, "引导换微信号", "非微信处理", 101, 880, 290,
                "明白的，这个号不是微信的话，我马上给您发条带顾问二维码的短信，您方便时扫一下就能领取升学指南，好吗？",
                true, 3, 25, true, "B类(一般)", List.of(
                        branch(31, "同意短信", "SYS_ACCEPT", "肯定", true, false, "好的,行,发短信,可以,嗯", 97645L),
                        branch(32, "拒绝", "SYS_REFUSE", "拒绝", true, false, "不用,别发,不需要", 97646L),
                        branch(33, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 97645L)
                ));
        Map<String, Object> n6 = jumpNode(97645L, "加微成功结束", "高意向成交", 340, 560,
                "好的！我这边马上用企业微信添加您并发送《本科志愿规划指南》，请注意查收，祝孩子金榜题名，再见！",
                "hangup", null, "结束成功", true, "A类(较强)");
        Map<String, Object> n7 = jumpNode(97646L, "礼貌结束挂机", "普通结束", 660, 560,
                "好的，不打扰您休息了，有升学问题随时欢迎联系我们，再见！",
                "hangup", null, "结束失败", false, "D类(需筛选)");

        Map<String, Object> flow1 = new LinkedHashMap<>();
        flow1.put("id", 25778L);
        flow1.put("name", "开场白");
        flow1.put("nodes", List.of(n1, n2, n3, n4, n5, n6, n7));

        // Main flow 2: 异议挽回 (id=25780)
        Map<String, Object> r1 = node(97701L, "挽回确认", "异议挽回", 101, 340, 40,
                "完全免费不占用您时间，咱们只发资料不频繁打扰，加您当前手机号微信通过一下就行，您看可以吗？",
                true, 3, 25, false, "C类(很少)", List.of(
                        branch(41, "挽回成功", "SYS_ACCEPT", "肯定", true, false, "好吧,可以,行,发吧,加吧", 97702L),
                        branch(42, "坚决拒绝", "SYS_REFUSE", "拒绝", true, false, "不用了,不需要,别加,挂了", 97703L),
                        branch(43, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 97703L)
                ));
        Map<String, Object> r2 = jumpNode(97702L, "挽回成功挂机", "挽回转化", 180, 300,
                "太感谢您的信任，资料马上通过微信发您，祝孩子学习进步，再见！",
                "hangup", null, "结束成功", true, "B类(一般)");
        Map<String, Object> r3 = jumpNode(97703L, "礼貌告别挂机", "确认拒绝", 520, 300,
                "好的理解您，不打扰您工作了，祝您生活愉快，再见！",
                "hangup", null, "结束失败", true, "E类(需再次跟进)");

        Map<String, Object> flow2 = new LinkedHashMap<>();
        flow2.put("id", 25780L);
        flow2.put("name", "异议挽回");
        flow2.put("nodes", List.of(r1, r2, r3));

        // Multi-turn flow (flowType=20): 校区预约多轮会话 (id=26001)
        Map<String, Object> m1 = node(98001L, "确认到访校区", "多轮预约", 101, 320, 40,
                "请问您平时去文三路校区还是滨江校区更方便呀？我可以帮您预留周末一对一规划师名额。",
                true, 3, 25, true, "A类(较强)", List.of(
                        branch(51, "选择校区", "SYS_ACCEPT", "肯定", true, false, "文三路,滨江,周末,周六,周日,都可以", 98002L),
                        branch(52, "暂不到店", "SYS_REFUSE", "拒绝", true, false, "先发资料,不去,太远了,线上看", 98002L),
                        branch(53, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 98002L)
                ));
        Map<String, Object> m2 = jumpNode(98002L, "返回主流程", "多轮结束", 320, 280,
                "好的已经帮您备注好了！",
                "next", null, "返回主流程", true, "A类(较强)");

        Map<String, Object> multiFlow = new LinkedHashMap<>();
        multiFlow.put("id", 26001L);
        multiFlow.put("name", "线下校区预约");
        multiFlow.put("nodes", List.of(m1, m2));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("10", List.of(flow1, flow2));
        res.put("20", List.of(multiFlow));
        return res;
    }

    private Map<String, Object> buildTaxFlows() {
        Map<String, Object> n1 = node(99101L, "财税开场白", "企服触达", 101, 340, 40,
                "您好！这边是企服财税顾问，今年小微企业年度汇算清缴快开始了，请问贵公司目前有专职会计还是找代账公司处理呀？",
                true, 3, 25, false, "C类(很少)", List.of(
                        branch(1, "有需求", "SYS_ACCEPT", "肯定", true, false, "没有,想换,多少钱,了解一下,代账", 99102L),
                        branch(2, "拒绝", "SYS_REFUSE", "拒绝", true, false, "不需要,有会计了,不用,挂了", 99103L),
                        branch(3, "未识别", "SYS_UNKNOW", "默认", true, false, "未匹配兜底", 99102L)
                ));
        Map<String, Object> n2 = jumpNode(99102L, "加微发报价", "意向成交", 180, 300,
                "好的，我加您微信发一份透明代账套餐和最新税收减免清单，您有空对比看看，再见！",
                "hangup", null, "结束成功", true, "A类(较强)");
        Map<String, Object> n3 = jumpNode(99103L, "礼貌结束", "普通挂机", 520, 300,
                "好的不打扰您，祝贵司生意兴隆，再见！",
                "hangup", null, "结束失败", false, "D类(需筛选)");

        Map<String, Object> flow1 = new LinkedHashMap<>();
        flow1.put("id", 29100L);
        flow1.put("name", "开场白");
        flow1.put("nodes", List.of(n1, n2, n3));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("10", List.of(flow1));
        res.put("20", List.of());
        return res;
    }

    private Map<String, Object> node(
            Long id, String name, String tag, int nodeType, int x, int y, String aiword,
            boolean isBreak, int breakMode, int breakPercent, boolean setGrade, String grade,
            List<Map<String, Object>> branches
    ) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("name", name);
        n.put("tag", tag);
        n.put("nodeType", nodeType);
        n.put("x", x);
        n.put("y", y);
        n.put("aiword", aiword);
        n.put("extraWords", List.of());
        n.put("isRecord", 1);
        n.put("enabledLlm", false);
        n.put("allBranchSwitch", false);
        n.put("unknowPriority", "node");
        n.put("repeatEnable", true);
        n.put("repeatCount", 1);
        n.put("isBreak", isBreak);
        n.put("breakMode", breakMode);
        n.put("breakPercent", breakPercent);
        n.put("setGrade", setGrade);
        n.put("grade", grade);
        n.put("speedEnable", true);
        n.put("responseSpeed", 1004);
        n.put("sendSms", false);
        n.put("smsTemplateId", 101);
        n.put("branches", branches);
        return n;
    }

    private Map<String, Object> jumpNode(
            Long id, String name, String tag, int x, int y, String aiword,
            String jumpType, Long jumpTargetFlowId, String jumpTargetFlowName,
            boolean setGrade, String grade
    ) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("name", name);
        n.put("tag", tag);
        n.put("nodeType", 301);
        n.put("x", x);
        n.put("y", y);
        n.put("aiword", aiword);
        n.put("isRecord", 1);
        n.put("enabledLlm", false);
        n.put("jumpType", jumpType);
        n.put("jumpTargetFlowId", jumpTargetFlowId);
        n.put("jumpTargetFlowName", jumpTargetFlowName);
        n.put("jumpBreakMode", "default");
        n.put("isBreak", false);
        n.put("setGrade", setGrade);
        n.put("grade", grade);
        n.put("sendSms", false);
        n.put("smsTemplateId", 0);
        return n;
    }

    private Map<String, Object> branch(
            int id, String title, String sysName, String attr, boolean checked, boolean custom,
            String keys, Long targetNodeId
    ) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id);
        b.put("title", title);
        b.put("sysName", sysName);
        b.put("attr", attr);
        b.put("checked", checked);
        b.put("locked", "SYS_UNKNOW".equals(sysName));
        b.put("custom", custom);
        b.put("keys", keys);
        b.put("ask", "");
        b.put("score", "肯定".equals(attr) ? 10 : 0);
        b.put("targetNodeId", targetNodeId);
        return b;
    }

    private Map<String, Object> buildRichSettings() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("callTimeout", 45);
        s.put("silenceInterval", 6);
        s.put("maxCallMin", 10);
        s.put("transferTimeout", 25);
        s.put("cacheAccel", "on");
        s.put("assistantHangup", true);
        s.put("enhancedDetect", true);
        s.put("hangupTime", 8);
        // The three values the editor offers a fixed list for: a default outside it shows as a blank select or a raw number
        s.put("backVoice", "无背景音");
        s.put("backVolume", 0);
        s.put("denoiseLevel", 2);
        s.put("neuralDenoise", true);
        s.put("globalSpeed", 1004);
        s.put("keywordMode", "zh");
        s.put("asrStartSentence", 1);
        s.put("tvHangup", "off");
        s.put("hotwords", List.of("本科", "高三", "志愿", "微信"));
        s.put("waitUserFirst", false);
        s.put("acceptInterrupt", "allow");
        s.put("defaultGrade", "C类(很少)");
        s.put("audioMode", "hybrid");
        s.put("selectedVoice", "晓悦 · 亲和女声");
        s.put("voiceSpeed", 1.0);
        s.put("voiceVolume", 100);
        s.put("llmEnabled", false);
        s.put("llmProvider", "deepseek");
        s.put("llmMap", "按默认节点分支流转");
        s.put("llmPrompt", "你是专业友好的升学规划顾问，回复简洁自然。");
        s.put("analysisEnabled", true);
        s.put("analysisMinDuration", 15);
        s.put("analysisMinRounds", 2);
        s.put("analysisPrompt", "请综合对话判断客户意向等级并给出下一步跟进建议。");
        s.put("analysisOutput", "意向等级 / 核心诉求 / 跟进建议");
        s.put("hangupKeywords", "投诉,12315,骚扰");
        return s;
    }

    private List<Map<String, Object>> buildRichAfterCallRules() {
        return List.of(
                Map.of("id", 1, "grade", "A类(较强)", "hits", 24, "conditions", List.of(
                        Map.of("field", "肯定次数", "op", ">=", "value", "2"),
                        Map.of("field", "对话轮次", "op", ">=", "value", "3")
                )),
                Map.of("id", 2, "grade", "B类(一般)", "hits", 41, "conditions", List.of(
                        Map.of("field", "命中业务问题", "op", ">=", "value", "1")
                )),
                Map.of("id", 3, "grade", "E类(需再次跟进)", "hits", 12, "conditions", List.of(
                        Map.of("field", "拒绝次数", "op", ">=", "value", "2")
                ))
        );
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("Seed JSON serialize failed", e);
        }
    }
}
