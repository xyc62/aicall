package com.aicall.module.bot.service;

import com.aicall.module.bot.entity.BotKnowledge;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.entity.BotScriptRevision;
import com.aicall.module.bot.entity.BotSemanticLabel;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Frontend-Native Graph Compiler:
 * Compiles Vue Flow's exact flows/nodes/branches/kb/afterCall/settings JSON into a canonical,
 * validated CompiledScriptGraph with strict per-node allowedNextNodeIds for the anti-jump runtime.
 */
@Service
public class ScriptGraphCompiler {
    // Detects backreferences, lookarounds, nested quantifiers ((a)+)+ / (a+)+, alternation-quantifier (a|aa)+, huge {100,}
    private static final Pattern DANGEROUS_REGEX = Pattern.compile(
            "(\\\\[1-9])|(\\(\\?[<=!])|(\\([^)]*[+*|][^)]*\\)\\s*[+*{])|(\\{\\d{3,})"
    );
    private static final int MAX_JUMP_HOPS = 5;
    private static final Set<String> SYS_KEYWORD_BRANCHES = Set.of("SYS_ACCEPT", "SYS_DENY", "SYS_REFUSE");

    private final ObjectMapper objectMapper;

    public ScriptGraphCompiler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record CompileResult(
            Map<String, Object> graph,
            String compiledHash,
            List<String> errors,
            List<String> warnings
    ) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    public CompileResult compile(
            BotScript script,
            BotScriptRevision revision,
            List<BotKnowledge> kbList,
            List<BotSemanticLabel> labels
    ) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        Map<String, Object> rawFlowsMap = readMap(revision.getFlowsJson());
        List<Map<String, Object>> mainFlows = readFlowList(rawFlowsMap.get("10"));
        List<Map<String, Object>> multiFlows = readFlowList(rawFlowsMap.get("20"));
        Map<String, Object> settings = readMap(revision.getSettingsJson());
        List<Map<String, Object>> afterCallRules = readList(revision.getAfterCallJson());

        Map<String, Map<String, Object>> compiledFlows = new LinkedHashMap<>();
        Map<String, Map<String, Object>> compiledNodes = new LinkedHashMap<>();
        Map<Long, Long> flowFirstNode = new LinkedHashMap<>();
        Map<String, Long> flowFirstNodeByName = new LinkedHashMap<>();
        Map<Long, Long> nextMainFlowFirstNode = new LinkedHashMap<>();
        Set<Long> allNodeIds = new LinkedHashSet<>();

        Long entryFlowId = null;
        Long entryNodeId = null;

        // Pass 1: Index all flows & nodes (reject duplicate node IDs as compile error)
        List<Long> mainFlowOrder = new ArrayList<>();
        for (int ft : new int[]{10, 20}) {
            List<Map<String, Object>> list = ft == 10 ? mainFlows : multiFlows;
            for (Map<String, Object> flow : list) {
                Long fid = toLong(flow.get("id"));
                if (fid == null) continue;
                String fname = str(flow.get("name"), "未命名流程");
                List<Map<String, Object>> nodes = readFlowList(flow.get("nodes"));
                List<Long> nodeIds = new ArrayList<>();
                for (Map<String, Object> node : nodes) {
                    Long nid = toLong(node.get("id"));
                    if (nid == null) continue;
                    if (!allNodeIds.add(nid)) {
                        errors.add("检测到重复节点 ID " + nid + "（流程「" + fname + "」），请删除或重建冲突节点");
                        continue;
                    }
                    nodeIds.add(nid);
                }
                Long firstId = nodeIds.isEmpty() ? null : nodeIds.get(0);
                flowFirstNode.put(fid, firstId);
                if (firstId != null) {
                    flowFirstNodeByName.putIfAbsent(fname, firstId);
                }
                if (ft == 10) {
                    mainFlowOrder.add(fid);
                    if (entryFlowId == null && firstId != null) {
                        entryFlowId = fid;
                        entryNodeId = firstId;
                    }
                }
                Map<String, Object> fObj = new LinkedHashMap<>();
                fObj.put("id", fid);
                fObj.put("name", fname);
                fObj.put("flowType", ft);
                fObj.put("firstNodeId", firstId);
                fObj.put("nodeIds", nodeIds);
                compiledFlows.put(String.valueOf(fid), fObj);
            }
        }

        // Precompute next main-flow first node for 301 jumpType == "next" on main flows
        for (int i = 0; i < mainFlowOrder.size() - 1; i++) {
            Long curFid = mainFlowOrder.get(i);
            Long nxtFirst = flowFirstNode.get(mainFlowOrder.get(i + 1));
            if (nxtFirst != null) {
                nextMainFlowFirstNode.put(curFid, nxtFirst);
            }
        }

        if (entryNodeId == null) {
            errors.add("主流程缺少有效起始节点，无法编译话术");
        }

        // Pass 2: Compile every node with strict allowedNextNodeIds allow-list
        for (int ft : new int[]{10, 20}) {
            List<Map<String, Object>> list = ft == 10 ? mainFlows : multiFlows;
            for (Map<String, Object> flow : list) {
                Long fid = toLong(flow.get("id"));
                if (fid == null) continue;
                String fname = str(flow.get("name"), "未命名流程");
                List<Map<String, Object>> nodes = readFlowList(flow.get("nodes"));
                for (int idx = 0; idx < nodes.size(); idx++) {
                    Map<String, Object> raw = nodes.get(idx);
                    Long nid = toLong(raw.get("id"));
                    if (nid == null || compiledNodes.containsKey(String.valueOf(nid))) continue;
                    int nodeType = toInt(raw.get("nodeType"), 101);
                    String nname = str(raw.get("name"), "节点" + nid);

                    Set<Long> allowedNext = new LinkedHashSet<>();
                    List<Map<String, Object>> compiledBranches = new ArrayList<>();

                    boolean allBranchSwitch = toBool(raw.get("allBranchSwitch"));
                    Long allTargetNodeId = toLong(raw.get("allTargetNodeId"));
                    if (allBranchSwitch) {
                        if (allTargetNodeId != null) {
                            if (allNodeIds.contains(allTargetNodeId)) {
                                allowedNext.add(allTargetNodeId);
                            } else {
                                warnings.add("节点「" + nname + "」全部流转指向不存在的节点 " + allTargetNodeId);
                                allTargetNodeId = null;
                            }
                        } else {
                            warnings.add("节点「" + nname + "」开启了全部流转但未连接目标节点");
                        }
                    } else {
                        List<Map<String, Object>> rawBranches = readFlowList(raw.get("branches"));
                        for (Map<String, Object> b : rawBranches) {
                            boolean checked = toBool(b.get("checked"));
                            String sysName = b.get("sysName") == null ? null : str(b.get("sysName"), "");
                            if (sysName != null && sysName.isEmpty()) sysName = null;
                            String title = str(b.get("title"), "分支");
                            Long targetId = toLong(b.get("targetNodeId"));
                            String keys = str(b.get("keys"), "");

                            if (checked || "SYS_UNKNOW".equals(sysName)) {
                                if (targetId != null) {
                                    if (allNodeIds.contains(targetId)) {
                                        allowedNext.add(targetId);
                                    } else {
                                        warnings.add("节点「" + nname + "」分支「" + title + "」指向已删除节点 " + targetId);
                                        targetId = null;
                                    }
                                }
                                List<String> validPatterns = sanitizePatterns(keys, "节点「" + nname + "」分支「" + title + "」", warnings);
                                Map<String, Object> cb = new LinkedHashMap<>();
                                cb.put("id", toLong(b.get("id")));
                                cb.put("title", title);
                                cb.put("sysName", sysName);
                                cb.put("attr", str(b.get("attr"), "默认"));
                                cb.put("checked", checked);
                                cb.put("custom", toBool(b.get("custom")));
                                cb.put("keys", keys);
                                cb.put("patterns", validPatterns);
                                cb.put("score", toInt(b.get("score"), 0));
                                cb.put("targetNodeId", targetId);
                                // The shared words are merged by the runtime, never baked into patterns, so editing them
                                // needs no republish; a branch saved before the field existed inherits
                                cb.put("useSysKeys", sysName != null && SYS_KEYWORD_BRANCHES.contains(sysName)
                                        && (b.get("useSysKeys") == null || toBool(b.get("useSysKeys"))));
                                compiledBranches.add(cb);
                            }
                        }
                    }

                    // Handle 301 jump node target (specified OR main-flow next)
                    String jumpType = str(raw.get("jumpType"), "");
                    Long jumpTargetFlowId = toLong(raw.get("jumpTargetFlowId"));
                    Long resolvedJumpNodeId = null;
                    if (nodeType == 301) {
                        if ("specified".equals(jumpType) && jumpTargetFlowId != null) {
                            resolvedJumpNodeId = flowFirstNode.get(jumpTargetFlowId);
                            if (resolvedJumpNodeId != null) {
                                allowedNext.add(resolvedJumpNodeId);
                            } else {
                                warnings.add("跳转节点「" + nname + "」指向的目标流程 " + jumpTargetFlowId + " 为空或不存在");
                            }
                        } else if ("next".equals(jumpType) && ft == 10) {
                            resolvedJumpNodeId = nextMainFlowFirstNode.get(fid);
                            if (resolvedJumpNodeId != null) {
                                allowedNext.add(resolvedJumpNodeId);
                            }
                        }
                    }

                    Map<String, Object> cn = new LinkedHashMap<>();
                    cn.put("id", nid);
                    cn.put("name", nname);
                    cn.put("tag", str(raw.get("tag"), ""));
                    cn.put("flowId", fid);
                    cn.put("flowName", fname);
                    cn.put("flowType", ft);
                    cn.put("orderIndex", idx);
                    cn.put("nodeType", nodeType);
                    cn.put("aiword", str(raw.get("aiword"), ""));
                    cn.put("extraWords", readStringList(raw.get("extraWords")));
                    cn.put("isRecord", toInt(raw.get("isRecord"), 1));
                    cn.put("enabledLlm", toBool(raw.get("enabledLlm")));
                    cn.put("allBranchSwitch", allBranchSwitch);
                    cn.put("allTargetNodeId", allTargetNodeId);
                    cn.put("unknowPriority", "kb".equals(str(raw.get("unknowPriority"), "node")) ? "kb" : "node");
                    cn.put("repeatEnable", toBool(raw.get("repeatEnable")));
                    cn.put("repeatCount", Math.max(0, Math.min(toInt(raw.get("repeatCount"), 1), 5)));
                    cn.put("isBreak", raw.containsKey("isBreak") ? toBool(raw.get("isBreak")) : true);
                    cn.put("breakMode", toInt(raw.get("breakMode"), 3));
                    cn.put("breakPercent", Math.max(0, Math.min(toInt(raw.get("breakPercent"), 25), 100)));
                    cn.put("speedEnable", toBool(raw.get("speedEnable")));
                    cn.put("responseSpeed", toInt(raw.get("responseSpeed"), 1004));
                    cn.put("jumpType", jumpType);
                    cn.put("jumpTargetFlowId", jumpTargetFlowId);
                    cn.put("jumpTargetFlowName", str(raw.get("jumpTargetFlowName"), ""));
                    cn.put("resolvedJumpNodeId", resolvedJumpNodeId);
                    cn.put("jumpBreakMode", str(raw.get("jumpBreakMode"), "default"));
                    cn.put("setGrade", toBool(raw.get("setGrade")));
                    cn.put("grade", str(raw.get("grade"), ""));
                    cn.put("sendSms", toBool(raw.get("sendSms")));
                    cn.put("smsTemplateId", toInt(raw.get("smsTemplateId"), 0));
                    cn.put("branches", compiledBranches);
                    cn.put("allowedNextNodeIds", new ArrayList<>(allowedNext));
                    compiledNodes.put(String.valueOf(nid), cn);
                }
            }
        }

        // Pass 3: Full pure-301 jump cycle detection (NO early hop cutoff!) + chain length limit check
        for (Map<String, Object> node : compiledNodes.values()) {
            if (toInt(node.get("nodeType"), 101) != 301) continue;
            Set<Long> visited = new HashSet<>();
            Long curId = toLong(node.get("id"));
            int hops = 0;
            while (curId != null) {
                if (!visited.add(curId)) {
                    errors.add("检测到跳转节点死循环（涉及节点 ID " + curId + "），请修正跨流程跳转");
                    break;
                }
                Map<String, Object> cur = compiledNodes.get(String.valueOf(curId));
                if (cur == null || toInt(cur.get("nodeType"), 101) != 301) break;
                curId = toLong(cur.get("resolvedJumpNodeId"));
                hops++;
            }
            if (hops > MAX_JUMP_HOPS && errors.stream().noneMatch(e -> e.contains("死循环"))) {
                warnings.add("跳转节点「" + node.get("name") + "」连续跨流程跳转超过 " + MAX_JUMP_HOPS + " 跳");
            }
        }

        // Pass 4: Compile Knowledge Base (highPriority first, then id)
        List<BotKnowledge> sortedKb = new ArrayList<>(kbList == null ? List.of() : kbList);
        sortedKb.sort(Comparator
                .comparingInt((BotKnowledge k) -> k.getHighPriority() != null && k.getHighPriority() == 1 ? 0 : 1)
                .thenComparing(BotKnowledge::getId, Comparator.nullsLast(Long::compareTo)));

        List<Map<String, Object>> compiledKb = new ArrayList<>();
        for (BotKnowledge kb : sortedKb) {
            List<String> patterns = sanitizePatterns(kb.getKeysText(), "知识库「" + kb.getTitle() + "」", warnings);
            List<Map<String, Object>> voices = readList(kb.getVoicesJson());
            Map<String, Object> extra = readMap(kb.getExtraJson());
            Long kbResolvedNodeId = resolveKbTarget(kb.getJumpTarget(), allNodeIds, flowFirstNode, flowFirstNodeByName);
            Map<String, Object> ck = new LinkedHashMap<>();
            ck.put("id", kb.getId());
            ck.put("groupName", kb.getGroupName());
            ck.put("title", kb.getTitle());
            ck.put("kbType", kb.getKbType());
            ck.put("tag", kb.getTag());
            ck.put("highPriority", kb.getHighPriority() != null && kb.getHighPriority() == 1);
            ck.put("keys", kb.getKeysText());
            ck.put("ask", kb.getAskText() == null ? "" : kb.getAskText());
            ck.put("patterns", patterns);
            ck.put("answerType", kb.getAnswerType());
            ck.put("multiFlowId", kb.getMultiFlowId());
            if ("multi".equals(kb.getAnswerType()) && kb.getMultiFlowId() != null
                    && !flowFirstNode.containsKey(kb.getMultiFlowId())) {
                warnings.add("知识库「" + kb.getTitle() + "」关联的多轮会话流程 " + kb.getMultiFlowId() + " 不存在");
            }
            ck.put("jumpType", kb.getJumpType());
            ck.put("jumpTarget", kb.getJumpTarget());
            ck.put("resolvedJumpNodeId", kbResolvedNodeId);
            ck.put("followMain", kb.getFollowMain() == null || kb.getFollowMain() == 1);
            ck.put("setGrade", kb.getSetGrade() != null && kb.getSetGrade() == 1);
            ck.put("grade", kb.getGrade());
            ck.put("joinBlack", kb.getJoinBlack() != null && kb.getJoinBlack() == 1);
            ck.put("voices", voices);
            ck.put("continuousPlayNum", toInt(extra.get("continuousPlayNum"), 0));
            compiledKb.add(ck);
        }

        // Pass 5: Compile Semantic Labels
        List<Map<String, Object>> compiledLabels = new ArrayList<>();
        if (labels != null) {
            for (BotSemanticLabel lbl : labels) {
                List<String> patterns = sanitizePatterns(lbl.getKeysText(), "语义标签「" + lbl.getName() + "」", warnings);
                Map<String, Object> cl = new LinkedHashMap<>();
                cl.put("id", lbl.getId());
                cl.put("name", lbl.getName());
                cl.put("keys", lbl.getKeysText());
                cl.put("patterns", patterns);
                compiledLabels.add(cl);
            }
        }

        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("scriptId", script.getId());
        graph.put("revisionId", revision.getId());
        graph.put("versionNo", revision.getVersionNo());
        graph.put("scriptName", script.getName());
        graph.put("entryFlowId", entryFlowId);
        graph.put("entryNodeId", entryNodeId);
        graph.put("nextMainFlowFirstNode", stringifyKeys(nextMainFlowFirstNode));
        graph.put("flows", compiledFlows);
        graph.put("nodes", compiledNodes);
        graph.put("knowledge", compiledKb);
        graph.put("afterCallRules", afterCallRules);
        graph.put("settings", settings);
        graph.put("semanticLabels", compiledLabels);

        String hash = sha256Hex(toJson(graph));
        graph.put("compiledHash", hash);
        return new CompileResult(graph, hash, errors, warnings);
    }

    private Long resolveKbTarget(
            String jumpTarget, Set<Long> allNodeIds, Map<Long, Long> flowFirstNode, Map<String, Long> flowFirstNodeByName
    ) {
        if (jumpTarget == null || jumpTarget.isBlank()) return null;
        String clean = jumpTarget.trim();
        Long asNum = toLong(clean);
        if (asNum != null) {
            if (allNodeIds.contains(asNum)) return asNum;
            if (flowFirstNode.containsKey(asNum)) return flowFirstNode.get(asNum);
        }
        return flowFirstNodeByName.get(clean);
    }

    private Map<String, Long> stringifyKeys(Map<Long, Long> src) {
        Map<String, Long> out = new LinkedHashMap<>();
        src.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * P0-2 Fix: Escape regex metacharacters in a Python/PCRE-compatible way (never use Java Pattern.quote \Q...\E!).
     */
    private String escapeRegexLiteral(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() * 2);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ("\\.^$*+?{}[]|()".indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private List<String> sanitizePatterns(String rawKeys, String ctx, List<String> warnings) {
        if (rawKeys == null || rawKeys.isBlank()) return List.of();
        String[] parts = rawKeys.split("[,，\\n](?![^{]*})");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            String token = p.trim();
            if (token.isEmpty()) continue;
            if (token.length() > 120) {
                warnings.add(ctx + " 包含超长规则已忽略");
                continue;
            }
            if (DANGEROUS_REGEX.matcher(token).find()) {
                warnings.add(ctx + " 包含不安全正则（已降级为字面匹配）: " + token);
                out.add(escapeRegexLiteral(token));
                continue;
            }
            try {
                Pattern.compile(token);
                out.add(token);
            } catch (PatternSyntaxException e) {
                warnings.add(ctx + " 规则正则语法非法（已降级为字面匹配）: " + token);
                out.add(escapeRegexLiteral(token));
            }
        }
        return out;
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 failed", e);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readFlowList(Object raw) {
        if (raw instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            }
            return out;
        }
        return List.of();
    }

    private List<String> readStringList(Object raw) {
        if (raw instanceof Collection<?> col) {
            List<String> out = new ArrayList<>();
            for (Object item : col) {
                String s = str(item, "");
                if (!s.isEmpty()) out.add(s);
            }
            return out;
        }
        return List.of();
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private List<Map<String, Object>> readList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialize failed", e);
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

    private int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equalsIgnoreCase(String.valueOf(v));
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }
}
