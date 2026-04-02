package com.getjobs.worker.boss;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

import static com.getjobs.worker.boss.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href=
 * "https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * Boss直聘自动投递
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Boss {
    private static final String JOB_LIST_SELECTOR = "//ul[contains(@class, 'rec-job-list')]";
    private static final String JOB_CARD_SELECTOR = JOB_LIST_SELECTOR + "//li[contains(@class, 'job-card-box')]";
    private static final String JOB_CARD_FALLBACK_SELECTOR = "xpath=//a[contains(@href,'/job_detail/')]/ancestor::div[contains(@class,'sub-li')][1]";
    private static final String JOB_DETAIL_LINK_SELECTOR = "a[href*='/job_detail/']";
    private static final String JOB_RECOMMEND_RESULT_SELECTOR = ".job-recommend-result";
    private static final String SEARCH_RESULT_ROOT_SELECTOR = ".job-list-container, .search-job-result, .job-recommend-result";
    private static final List<String> SEARCH_PAGE_PATHS = List.of("/web/geek/jobs", "/web/geek/job");
    private static final String SECURITY_CHECK_MESSAGE = "Boss触发安全校验，请先在Boss标签页完成验证后，再重新点击“开始投递”。";
    private static final String SECURITY_CHECK_WAITING_MESSAGE = "Boss触发安全校验，请先在Boss标签页完成验证，系统正在等待验证通过...";
    private static final String SECURITY_CHECK_RESOLVED_MESSAGE = "Boss安全校验已通过，继续投递。";
    private static final String SEARCH_PAGE_MESSAGE = "Boss未进入职位搜索页，请先确认Boss标签页未停留在聊天页或其他页面后，再重新点击“开始投递”。";
    private static final String EMPTY_RESULT_MESSAGE = "Boss当前筛选条件下暂无可投递岗位，已跳过本轮关键词。";

    @Setter
    private Page page;
    @Setter
    private BossConfig config;
    private final BossService bossService;
    private final AiService aiService;
    private Set<String> blackCompanies;
    private Set<String> blackRecruiters;
    private Set<String> blackJobs;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;
    private String currentSearchUrl;

    private final List<Job> resultList = new ArrayList<>();

    private enum JobListState {
        READY,
        EMPTY,
        CANCELLED
    }

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 aiService

    public void prepare() {
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单
        this.blackCompanies = bossService.getBlackCompanies();
        this.blackRecruiters = bossService.getBlackRecruiters();
        this.blackJobs = bossService.getBlackJobs();

        log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位({})",
                blackCompanies != null ? blackCompanies.size() : 0,
                blackRecruiters != null ? blackRecruiters.size() : 0,
                blackJobs != null ? blackJobs.size() : 0);
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库
    }

    /**
     * 执行投递
     */
    public int execute() {
        prepareExecutionPage();
        for (String cityCode : config.getCityCode()) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
            postJobByCity(cityCode);
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
        }
        return resultList.size();
    }

    private void prepareExecutionPage() {
        if (page == null) {
            return;
        }
        Page existingBossPage = findReusableBossPage();
        if (existingBossPage != null) {
            page = existingBossPage;
            try {
                page.setDefaultTimeout(60_000);
            } catch (Exception ignored) {
            }
            try {
                page.bringToFront();
            } catch (Exception ignored) {
            }
            log.info("已接管现有Boss页签作为投递工作页，当前页面：{}", getCurrentUrl());
            return;
        }
        try {
            Page taskPage = page.context().newPage();
            taskPage.setDefaultTimeout(60_000);
            page = taskPage;
            log.info("已为Boss投递任务创建独立工作页");
        } catch (Exception e) {
            log.warn("创建Boss独立工作页失败，继续复用当前页面: {}", e.getMessage());
        }
    }

    private void adoptBossPage(Page targetPage, String reason) {
        if (targetPage == null) {
            return;
        }
        page = targetPage;
        try {
            page.setDefaultTimeout(60_000);
        } catch (Exception ignored) {
        }
        try {
            page.bringToFront();
        } catch (Exception ignored) {
        }
        log.info("已切换Boss工作页({})，当前页面：{}", reason, getCurrentUrl());
    }

    private Page findReusableBossPage() {
        try {
            List<Page> pages = page.context().pages();
            Page homePageCandidate = null;
            ListIterator<Page> iterator = pages.listIterator(pages.size());
            while (iterator.hasPrevious()) {
                Page candidate = iterator.previous();
                String candidateUrl = getPageUrl(candidate);
                if (candidateUrl == null || !candidateUrl.contains("zhipin.com")) {
                    continue;
                }
                if (isSecurityCheckUrl(candidateUrl) || candidateUrl.contains("/web/geek/chat") || candidateUrl.contains("/job_detail/")) {
                    continue;
                }
                if (isJobSearchPage(candidateUrl)) {
                    return candidate;
                }
                if (homePageCandidate == null && isBossHomePage(candidateUrl)) {
                    homePageCandidate = candidate;
                }
            }
            return homePageCandidate;
        } catch (Exception e) {
            log.debug("扫描可复用Boss页签失败: {}", e.getMessage());
            return null;
        }
    }

    private Page findLatestBossSearchPage(Set<Page> excludePages) {
        try {
            List<Page> pages = page.context().pages();
            ListIterator<Page> iterator = pages.listIterator(pages.size());
            while (iterator.hasPrevious()) {
                Page candidate = iterator.previous();
                if (excludePages != null && excludePages.contains(candidate)) {
                    continue;
                }
                String candidateUrl = getPageUrl(candidate);
                if (candidateUrl == null || !candidateUrl.contains("zhipin.com")) {
                    continue;
                }
                if (isJobSearchPage(candidateUrl)) {
                    if (!isCompatibleSearchUrl(candidateUrl, currentSearchUrl)) {
                        continue;
                    }
                    return candidate;
                }
            }
        } catch (Exception e) {
            log.debug("查找Boss职位结果页失败: {}", e.getMessage());
        }
        return null;
    }

    private boolean switchToExistingSearchPage() {
        Page searchPage = findLatestBossSearchPage(null);
        if (searchPage == null) {
            return false;
        }
        if (searchPage != page) {
            adoptBossPage(searchPage, "已存在职位结果页");
        }
        return true;
    }

    private boolean switchToNewlyOpenedBossPage(Set<Page> knownPages) {
        try {
            List<Page> pages = page.context().pages();
            Page newBossPage = null;
            ListIterator<Page> iterator = pages.listIterator(pages.size());
            while (iterator.hasPrevious()) {
                Page candidate = iterator.previous();
                if (knownPages != null && knownPages.contains(candidate)) {
                    continue;
                }
                String candidateUrl = getPageUrl(candidate);
                if (candidateUrl == null || !candidateUrl.contains("zhipin.com")) {
                    continue;
                }
                if (isJobSearchPage(candidateUrl) || isSecurityCheckUrl(candidateUrl)) {
                    adoptBossPage(candidate, "首页搜索新开页");
                    return true;
                }
                if (newBossPage == null) {
                    newBossPage = candidate;
                }
            }
            if (newBossPage != null) {
                adoptBossPage(newBossPage, "首页搜索新开页");
                return true;
            }
        } catch (Exception e) {
            log.debug("切换Boss新开页失败: {}", e.getMessage());
        }
        return false;
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (Exception ignore) {
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (Exception e) {
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        boolean match = message.contains("不") || message.contains("感谢") || message.contains("但")
                                || message.contains("遗憾") || message.contains("需要本") || message.contains("对不");
                        boolean nomatch = message.contains("不是") || message.contains("不生");
                        if (match && !nomatch) {
                            if (blackCompanies.stream().anyMatch(companyName::contains)) {
                                continue;
                            }
                            companyName = companyName.replaceAll("\\.{3}", "");
                            if (companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")) {
                                blackCompanies.add(companyName);
                                // 保存到数据库
                                bossService.addBlacklist("company", companyName);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", companyName, message);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    page.evaluate("window.scrollTo(0, document.body.scrollHeight);");
                }
            } catch (Exception e) {
                log.error("滚动元素出错", e);
                break;
            }
        }
        log.info("黑名单公司数量：{}，本次新增：{}", (blackCompanies != null ? blackCompanies.size() : 0), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(blackCompanies != null ? blackCompanies : Collections.emptySet()));
        result.put("blackRecruiters", new HashSet<>(blackRecruiters != null ? blackRecruiters : Collections.emptySet()));
        result.put("blackJobs", new HashSet<>(blackJobs != null ? blackJobs : Collections.emptySet()));
        return result;
    }

    private void postJobByCity(String cityCode) {
        String searchUrl = getSearchUrl(cityCode);
        for (String keyword : config.getKeywords()) {
            // 检查是否需要停止
            if (shouldStopCallback.get()) {
                progressCallback.accept("用户取消投递", 0, 0);
                return;
            }

            int postCount = 0;
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);

            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            currentSearchUrl = normalizeSearchUrl(url);
            navigateToSearchPage(url);
            // 等待列表容器出现，若被 Boss 安全校验拦截则立刻给出明确提示。
            JobListState jobListState = waitForJobListOrSecurityCheck();
            if (jobListState == JobListState.CANCELLED) {
                return;
            }
            if (jobListState == JobListState.EMPTY) {
                log.info("【{}】当前筛选条件下未找到可投递岗位，跳过本轮", keyword);
                progressCallback.accept(EMPTY_RESULT_MESSAGE + " 关键词：" + keyword, 0, 0);
                continue;
            }

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            for (int i = 0; i < 5000; i++) { // 最多尝试约120次，避免死循环
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                assertNoSecurityCheck();
                Locator footer = page.locator("div#footer, #footer");
                if (footer.count() > 0 && footer.first().isVisible()) {
                    break; // 到达页面底部
                }
                // 按视口高度的90%渐进滚动，触发懒加载
                page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");

                // 获取卡片数量变化，判断是否需要强制触底
                Locator cardsProbe = getJobCardsLocator();
                int currentCount = cardsProbe.count();
                if (currentCount == lastCount) {
                    stableTries++;
                } else {
                    stableTries = 0;
                }
                lastCount = currentCount;

                if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                    page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)");
                    // 触底不再等待，继续检测 footer 出现
                }
            }
            // 统计最终岗位数量
            assertNoSecurityCheck();
            Locator cardsFinal = getJobCardsLocator();
            int loadedCount = cardsFinal.count();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 2. 回到页面顶部
            page.evaluate("window.scrollTo(0, 0);");
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历所有岗位
            Locator cards = getJobCardsLocator();
            int count = cards.count();
            for (int i = 0; i < count; i++) {
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", i, count);
                    return;
                }
                assertNoSecurityCheck();

                // 重新获取卡片，避免元素过期
                cards = getJobCardsLocator();
                // 在点击卡片时同步等待岗位详情接口返回，随后解析并入库
                Response detailResp = null;
                try {
                    if (i == 0 && count > 1) {
                        // 第一个卡片默认展开不会触发请求：先切到第二个，再切回第一个，并在返回第一个时监听响应
                        final Locator secondCard = cards.nth(1);
                        secondCard.click();
                        PlaywrightUtil.sleep(1);
                        final Locator firstCard = cards.nth(0);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, firstCard::click);
                    } else {
                        final Locator cardToClick = cards.nth(i);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, cardToClick::click);
                    }
                } catch (Throwable ignore) {
                }
                PlaywrightUtil.sleep(1);
                assertNoSecurityCheck();

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;

                if (detailResp != null) {
                    try {
                        String body = detailResp.text();
                        // 保存原始 JSON 便于调试
                        appendRawJson(body);
                        // 解析并入库（仅在点击卡片触发时执行）
                        processJobDetailJsonAndInsert(body);

                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;

                        if (jobInfo != null) {
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            jobDesc = jobInfo.optString("postDescription", "");
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                        }
                    } catch (Throwable e) {
                        log.debug("点击卡片后解析岗位详情用于过滤失败：{}", e.getMessage());
                    }
                }

                // 过滤（全部基于 JSON 字段），并输出过滤原因
                if (jobName != null && blackJobs != null && blackJobs.stream().anyMatch(jobName::contains)) {
                    String term = findMatchedTerm(blackJobs, jobName);
                    log.info("被过滤：职位黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName, term != null ? term : "");
                    continue;
                }
                // HR活跃状态过滤：当开启过滤开关且活跃描述包含“年”时，视为不活跃
                boolean hrInactiveByYear = bossActive != null && bossActive.contains("年");
                if (Boolean.TRUE.equals(config.getFilterDeadHR()) && hrInactiveByYear) {
                    log.info("被过滤：HR活跃状态包含‘年’ | 公司：{} | 岗位：{} | 活跃：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossActive);
                    continue;
                }
                if (bossCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(bossCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, bossCompany);
                    log.info("被过滤：公司黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany, jobName != null ? jobName : "", term != null ? term : "");
                    continue;
                }
                if (bossJobTitle != null && blackRecruiters != null && blackRecruiters.stream().anyMatch(bossJobTitle::contains)) {
                    String term = findMatchedTerm(blackRecruiters, bossJobTitle);
                    log.info("被过滤：招聘者黑名单命中 | 公司：{} | 岗位：{} | 招聘者：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossJobTitle, term != null ? term : "");
                    continue;
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");

                // 输出
                progressCallback.accept("正在投递：" + jobName, i + 1, count);
                resumeSubmission(keyword, job);
                postCount++;

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        page.evaluate("window.scrollBy(0, 140);");
                        PlaywrightUtil.sleep(1);
                    }
                } catch (Throwable ignore) {}
            }
            log.info("【{}】岗位已投递完毕！已投递岗位数量:{}", keyword, postCount);
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private void processJobDetailJsonAndInsert(String body) {
        if (body == null || body.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.getjobs.application.entity.BossJobDataEntity entity = new com.getjobs.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理
            boolean filtered = false;
            String companyName = entity.getCompanyName() != null ? entity.getCompanyName() : "";
            String positionName = entity.getJobName() != null ? entity.getJobName() : "";
            String hrPosition = entity.getHrPosition() != null ? entity.getHrPosition() : "";
            try {
                if (blackCompanies != null && blackCompanies.stream().anyMatch(companyName::contains)) filtered = true;
                if (!filtered && blackJobs != null && blackJobs.stream().anyMatch(positionName::contains)) filtered = true;
                if (!filtered && blackRecruiters != null && blackRecruiters.stream().anyMatch(hrPosition::contains)) filtered = true;
            } catch (Throwable ignore) {}

            // HR活跃状态过滤：开启过滤且活跃描述包含“年”，则标记为已过滤，但仍入库
            if (!filtered && Boolean.TRUE.equals(config.getFilterDeadHR())) {
                String hrActive = entity.getHrActiveStatus();
                if (hrActive != null && hrActive.contains("年")) {
                    filtered = true;
                }
            }

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            if (encryptId != null) {
                try {
                    boolean exists = false;
                    if (encryptUserId != null) {
        exists = bossService.existsBossJob(encryptId, encryptUserId);
                    } else {
        exists = bossService.existsBossJobByEncryptId(encryptId);
                    }
                    if (!exists) {
        bossService.insertBossJob(entity);
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    }
                } catch (Exception e) {
                    log.warn("岗位入库失败：{}", e.getMessage());
                }
            }
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
        }
    }

    public String decodeSalary(String text) {
        Map<Character, Character> fontMap = new HashMap<>();
        fontMap.put('\uE8F0', '0');
        fontMap.put('\uE8F1', '1');
        fontMap.put('\uE8F2', '2');
        fontMap.put('\uE8F3', '3');
        fontMap.put('\uE8F4', '4');
        fontMap.put('\uE8F5', '5');
        fontMap.put('\uE8F6', '6');
        fontMap.put('\uE8F7', '7');
        fontMap.put('\uE8F8', '8');
        fontMap.put('\uE8F9', '9');
        StringBuilder result = new StringBuilder();
        for (char c : text.toCharArray()) {
            result.append(fontMap.getOrDefault(c, c));
        }
        return result.toString();
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (Exception e) {
            // ignore
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    public static String buildSearchUrl(BossConfig config, String cityCode) {
        String baseUrl = "https://www.zhipin.com/web/geek/job";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        addParam(params, JobUtils.appendParam("city", cityCode));
        addParam(params, JobUtils.appendParam("jobType", config.getJobType()));
        addParam(params, JobUtils.appendListParam("salary", config.getSalary()));
        addParam(params, JobUtils.appendListParam("experience", config.getExperience()));
        addParam(params, JobUtils.appendListParam("degree", config.getDegree()));
        addParam(params, JobUtils.appendListParam("scale", config.getScale()));
        addParam(params, JobUtils.appendListParam("industry", config.getIndustry()));
        addParam(params, JobUtils.appendListParam("stage", config.getStage()));
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    private String getSearchUrl(String cityCode) {
        return buildSearchUrl(config, cityCode);
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private void resumeSubmission(String keyword, Job job) {
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return;
        }

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        // 2. 在新窗口打开详情页
        Page detailPage = page.context().newPage();
        detailPage.navigate(detailUrl);
        PlaywrightUtil.sleep(1);

        // 3. 查找"立即沟通"按钮
        Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
        boolean foundChatBtn = false;
        for (int i = 0; i < 5; i++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                try { detailPage.close(); } catch (Exception ignore) {}
                return;
            }
            if (chatBtn.count() > 0 && (chatBtn.first().textContent().contains("立即沟通"))) {
                foundChatBtn = true;
                break;
            }
            PlaywrightUtil.sleep(1);
        }
        if (!foundChatBtn) {
            log.warn("未找到立即沟通按钮，跳过岗位: {}", job.getJobName());
            // 关闭详情页
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return;
        }
        chatBtn.first().click();
        PlaywrightUtil.sleep(1);

        // 4. 等待聊天输入框
        Locator inputLocator = detailPage.locator("div#chat-input.chat-input[contenteditable='true'], textarea.input-area");
        boolean inputReady = false;
        for (int i = 0; i < 10; i++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                log.info("停止指令已触发，结束等待聊天输入框 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                try { detailPage.close(); } catch (Exception ignore) {}
                return;
            }
            if (inputLocator.count() > 0 && inputLocator.first().isVisible()) {
                inputReady = true;
                break;
            }
            PlaywrightUtil.sleep(1);
        }
        if (!inputReady) {
            log.warn("聊天输入框未出现，跳过: {}", job.getJobName());
            // 关闭详情页
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            return;
        }

        // 5. AI智能生成打招呼语
        String aiMessage = null;
        if (config.getEnableAI()) {
            String jd = job.getJobInfo();
            if (jd != null && !jd.isEmpty()) {
                aiMessage = generateAiMessage(keyword, job.getJobName(), jd);
            }
        }
        String message = isValidString(aiMessage) ? aiMessage : config.getSayHi();

        // 6. 输入打招呼语
        Locator input = inputLocator.first();
        input.click();
        Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
        if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
            input.fill(message);
        } else {
            // 对 contenteditable 节点写入文本并派发 input 事件
            input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
        }

        // 7. 点击发送按钮（div.send-message 或 button.btn-send）
        Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
        boolean sendSuccess = false;
        if (sendText.count() > 0) {
            sendText.first().click();
            PlaywrightUtil.sleep(1);
            sendSuccess = true;
            try {
                detailPage.locator("i.icon-close").first().click();
            } catch (Exception e) {
                log.error("发送文本小窗口关闭失败！");
            }
        } else {
            log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
        }

        // 8. 发送图片简历（可选）
        boolean imgResume = false;
        if (Boolean.TRUE.equals(config.getSendImgResume())) {
            imgResume = sendImageResume(detailPage);
        }

        log.info("投递完成 | 公司：{} | 岗位：{} | 薪资：{} | 招呼语：{} | 图片简历：{}", job.getCompanyName(), job.getJobName(), job.getSalary(), message, imgResume ? "已发送" : "未发送");

        // 9. 关闭新打开的详情页
        try {
            detailPage.close();
        } catch (Exception ignore) {
        }
        PlaywrightUtil.sleep(1);

        // 10. 更新数据库投递状态 & 成功投递加入结果
        if (sendSuccess) {
            // 从详情链接提取 encrypt_id，并映射到 encrypt_user_id
            String encryptId = extractEncryptId(detailUrl);
            String encryptUserId = encryptId != null ? encryptIdToUserId.get(encryptId) : null;
            if (encryptId != null && encryptUserId != null) {
                try {
        bossService.updateDeliveryStatus(encryptId, encryptUserId, "已投递");
                    log.info("投递成功 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), encryptId, encryptUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为已投递失败：{}", e.getMessage());
                }
            } else {
                log.debug("未能找到 encryptId/encryptUserId 用于更新投递状态，detailUrl: {}", detailUrl);
            }
            resultList.add(job);
        } else {
            // 若发生发送失败，也进行状态更新
            String encryptId = extractEncryptId(detailUrl);
            String encryptUserId = encryptId != null ? encryptIdToUserId.get(encryptId) : null;
            if (encryptId != null && encryptUserId != null) {
                try {
        bossService.updateDeliveryStatus(encryptId, encryptUserId, "投递失败");
                    log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), encryptId, encryptUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                }
            }
        }
    }

    

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    String body = null;
                    try {
                        body = resp.text();
                    } catch (Throwable ignore) {
                        // 某些情况下可能拿不到文本，忽略
                    }
                    if (body == null || body.isEmpty()) return;

                    // 保存原始 JSON 到 target/job.txt
                    appendRawJson(body);

                    // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
                    JSONObject root = new JSONObject(body);
                    JSONObject zpData = root.optJSONObject("zpData");
                    if (zpData == null) return;
                    JSONObject jobInfo = zpData.optJSONObject("jobInfo");
                    if (jobInfo == null) return;
                    String encryptId = jobInfo.optString("encryptId", null);
                    String encryptUserId = jobInfo.optString("encryptUserId", null);
                    if (encryptId != null && encryptUserId != null) {
                        encryptIdToUserId.put(encryptId, encryptUserId);
                    }
                }
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 追加保存原始 JSON 到 target/job.txt
     */
    private void appendRawJson(String body) {
        try {
            java.io.File dir = new java.io.File("target");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "job.txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(file, true)) {
                fw.write(body);
                fw.write(System.lineSeparator());
                fw.write("\n");
            }
        } catch (Exception e) {
            log.debug("写入 target/job.txt 失败：{}", e.getMessage());
        }
    }

    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isValidString(String str) {
        return str != null && !str.isEmpty();
    }

    private boolean sendImageResume(Page page) {
        try {
            // 0) 资源存在性校验，避免后续无效操作
            URL resourceUrlCheck = Boss.class.getResource("/resume.jpg");
            if (resourceUrlCheck == null) {
                log.error("资源文件 resume.jpg 不存在，跳过发送图片简历");
                return false;
            }

            // 进入聊天页
            if (!page.url().contains("/web/geek/chat")) {
                Locator chatBtn = page.locator("a.btn-startchat, a.op-btn-chat");
                if (chatBtn.count() == 0) {
                    log.warn("未找到【继续沟通/立即沟通】按钮，跳过发送图片简历");
                    return false;
                }
                chatBtn.first().click();
                page.waitForURL("**/web/geek/chat**", new Page.WaitForURLOptions().setTimeout(15_000));
            }

            // 1) 解析图片路径（在可能触发文件选择器前就准备好）
            java.nio.file.Path imagePath = resolveResumeImage();

            // 精准定位聊天工具栏内的图片输入，避免匹配到页面其他上传控件
            Locator imgContainer = page.locator("div.btn-sendimg[aria-label='发送图片'], div[aria-label='发送图片'].btn-sendimg");
            Locator imageInput = imgContainer.locator("input[type='file'][accept*='image']").first();
            if (imageInput.count() == 0) {
                // 若未渲染，尝试拦截系统文件选择器；若未出现则普通点击促使 input 出现
                if (imgContainer.count() > 0) {
                    boolean chooserHandled = false;
                    try {
                        com.microsoft.playwright.FileChooser chooser = page.waitForFileChooser(() -> {
                            imgContainer.first().click();
                        });
                        chooser.setFiles(imagePath);
                        chooserHandled = true;
                        log.info("通过 FileChooser 直接提交图片文件，避免系统窗口阻塞");
                    } catch (com.microsoft.playwright.PlaywrightException ignore) {
                        // 未弹出系统文件选择器，继续常规流程
                    }
                    if (!chooserHandled) {
                        PlaywrightUtil.sleep(1);
                        imageInput = imgContainer.locator("input[type='file'][accept*='image']").first();
                    }
                }
            }
            imageInput.waitFor(new Locator.WaitForOptions().setTimeout(10_000));

            // 上传图片
            imageInput.setInputFiles(imagePath);
            PlaywrightUtil.sleep(1);
            return true;
        } catch (Throwable e) {
            log.error("发送图片简历失败：{}", e.getMessage(), e);
            return false;
        }
    }

    private java.nio.file.Path resolveResumeImage() throws Exception {
        URL resourceUrl = Boss.class.getResource("/resume.jpg");
        if (resourceUrl == null) {
            throw new IllegalStateException("资源文件 /resume.jpg 未找到，请将图片放置到 src/main/resources 目录下");
        }
        if ("file".equalsIgnoreCase(resourceUrl.getProtocol())) {
            return java.nio.file.Paths.get(resourceUrl.toURI());
        }
        java.nio.file.Path temp = java.nio.file.Files.createTempFile("resume-", ".jpg");
        try (java.io.InputStream in = Boss.class.getResourceAsStream("/resume.jpg")) {
            if (in == null) {
                throw new IllegalStateException("无法从类路径读取 /resume.jpg 资源");
            }
            java.nio.file.Files.copy(in, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return temp;
    }

    /**
     * 检查岗位薪资是否符合预期
     *
     * @return boolean
     * true 不符合预期
     * false 符合预期
     * 期望的最低薪资如果比岗位最高薪资还小，则不符合（薪资给的太少）
     * 期望的最高薪资如果比岗位最低薪资还小，则不符合(要求太高满足不了)
     */
    private boolean isSalaryNotExpected(String salary) {
        try {
            // 1. 如果没有期望薪资范围，直接返回 false，表示"薪资并非不符合预期"
            List<Integer> expectedSalary = config.getExpectedSalary();
            if (!hasExpectedSalary(expectedSalary)) {
                return false;
            }

            // 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = removeYearBonusText(salary);

            // 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true，表示"薪资不符合预期"
            if (!isSalaryInExpectedFormat(salary)) {
                return true;
            }

            // 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = cleanSalaryText(salary);

            // 5. 判断是 "月薪" 还是 "日薪"
            String jobType = detectJobType(salary);
            salary = removeDayUnitIfNeeded(salary); // 如果是按天，则去除 "元/天"

            // 6. 解析薪资范围并检查是否超出预期
            Integer[] jobSalaryRange = parseSalaryRange(salary);
            return isSalaryOutOfRange(jobSalaryRange,
                    getMinimumSalary(expectedSalary),
                    getMaximumSalary(expectedSalary),
                    jobType);

        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            // 出错时，您可根据业务需求决定返回 true 或 false
            // 这里假设出错时无法判断，视为不满足预期 => 返回 true
            return true;
        }
    }

    /**
     * 是否存在有效的期望薪资范围
     */
    private boolean hasExpectedSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty();
    }

    /**
     * 去掉年终奖信息，如 "·15薪"、"·13薪"。
     */
    private String removeYearBonusText(String salary) {
        if (salary.contains("薪")) {
            // 使用正则去除 "·任意数字薪"
            return salary.replaceAll("·\\d+薪", "");
        }
        return salary;
    }

    /**
     * 判断是否是按天计薪，如发现 "元/天" 则认为是日薪
     */
    private String detectJobType(String salary) {
        if (salary.contains("元/天")) {
            return "day";
        }
        return "mouth";
    }

    /**
     * 如果是日薪，则去除 "元/天"
     */
    private String removeDayUnitIfNeeded(String salary) {
        if (salary.contains("元/天")) {
            return salary.replaceAll("元/天", "");
        }
        return salary;
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty() ? expectedSalary.get(0) : null;
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && expectedSalary.size() > 1 ? expectedSalary.get(1) : null;
    }

    private boolean isSalaryInExpectedFormat(String salaryText) {
        return salaryText.contains("K") || salaryText.contains("k") || salaryText.contains("元/天");
    }

    private String cleanSalaryText(String salaryText) {
        salaryText = salaryText.replace("K", "").replace("k", "");
        int dotIndex = salaryText.indexOf('·');
        if (dotIndex != -1) {
            salaryText = salaryText.substring(0, dotIndex);
        }
        return salaryText;
    }

    private boolean isSalaryOutOfRange(Integer[] jobSalary, Integer miniSalary, Integer maxSalary,
                                       String jobType) {
        if (jobSalary == null) {
            return true;
        }
        if (miniSalary == null) {
            return false;
        }
        if (Objects.equals("day", jobType)) {
            // 期望薪资转为平均每日的工资
            maxSalary = BigDecimal.valueOf(maxSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
            miniSalary = BigDecimal.valueOf(miniSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
        }
        // 如果职位薪资下限低于期望的最低薪资，返回不符合
        if (jobSalary[1] < miniSalary) {
            return true;
        }
        // 如果职位薪资上限高于期望的最高薪资，返回不符合
        return maxSalary != null && jobSalary[0] > maxSalary;
    }

    public boolean containsDeadStatus(String activeTimeText, List<String> deadStatus) {
        for (String status : deadStatus) {
            if (activeTimeText.contains(status)) {
                return true;// 一旦找到包含的值，立即返回 true
            }
        }
        return false;// 如果没有找到，返回 false
    }

    private String generateAiMessage(String keyword, String jobName, String jd) {
        AiEntity aiConfig = aiService.getAiConfig();
        String introduce = (aiConfig != null && aiConfig.getIntroduce() != null) ? aiConfig.getIntroduce() : "";
        String prompt = (aiConfig != null) ? aiConfig.getPrompt() : null;

        String requestMessage = (prompt != null)
                ? String.format(prompt, introduce, keyword, jobName, jd, config.getSayHi())
                : buildDefaultPrompt(introduce, keyword, jobName, jd);

        try {
            String result = aiService.sendRequest(requestMessage);
            if (result == null) {
                return config.getSayHi();
            }
            return result.toLowerCase().contains("false") ? config.getSayHi() : result;
        } catch (Exception e) {
            log.warn("AI请求失败，使用原有打招呼语: {}", e.getMessage());
            return config.getSayHi();
        }
    }

    private String buildDefaultPrompt(String introduce, String keyword, String jobName, String jd) {
        return "请基于以下信息生成简洁友好的中文打招呼语，不超过60字：\n" +
                "个人介绍：" + introduce + "\n" +
                "关键词：" + keyword + "\n" +
                "职位名称：" + jobName + "\n" +
                "职位描述：" + jd + "\n" +
                "参考语：" + config.getSayHi();
    }

    private Integer[] parseSalaryRange(String salaryText) {
        try {
            return Arrays.stream(salaryText.split("-")).map(s -> s.replaceAll("[^0-9]", "")) // 去除非数字字符
                    .map(Integer::parseInt) // 转换为Integer
                    .toArray(Integer[]::new); // 转换为Integer数组
        } catch (Exception e) {
            log.error("薪资解析异常！{}", e.getMessage(), e);
        }
        return null;
    }

    private JobListState waitForJobListOrSecurityCheck() {
        long deadline = System.currentTimeMillis() + 60_000;
        long emptyStateSince = -1L;
        long guardedSearchSince = -1L;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                return JobListState.CANCELLED;
            }

            assertNoSecurityCheck();
            assertOnSearchPage();

            String currentUrl = getCurrentUrl();
            if (isSecurityGuardedSearchUrl(currentUrl)) {
                if (guardedSearchSince < 0) {
                    guardedSearchSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - guardedSearchSince >= 3_000) {
                    recoverSecurityGuardedSearchPage(currentUrl);
                    guardedSearchSince = System.currentTimeMillis();
                    continue;
                }
            } else {
                guardedSearchSince = -1L;
            }

            try {
                Locator list = page.locator(JOB_LIST_SELECTOR);
                if (list.count() > 0 && list.first().isVisible()) {
                    return JobListState.READY;
                }
            } catch (Exception ignored) {
            }

            if (hasJobDetailLinks()) {
                return JobListState.READY;
            }

            if (isEmptyJobResultPage()) {
                if (emptyStateSince < 0) {
                    emptyStateSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - emptyStateSince >= 10_000) {
                    return JobListState.EMPTY;
                }
            } else {
                emptyStateSince = -1L;
            }

            PlaywrightUtil.sleep(1);
        }

        assertNoSecurityCheck();
        assertOnSearchPage();

        throw new RuntimeException("等待Boss职位列表加载超时，当前页面：" + getCurrentUrl());
    }

    private void navigateToSearchPage(String url) {
        url = normalizeSearchUrl(url);
        String initialUrl = getCurrentUrl();
        if (isBossHomePage(initialUrl) && shouldPreferHomeSearch(url) && searchFromBossHome(url)) {
            return;
        }
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                page.navigate(url, new Page.NavigateOptions()
                        .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                        .setTimeout(15_000));
            } catch (Exception e) {
                String currentUrl = getCurrentUrl();
                log.warn("Boss搜索页导航异常，第{}次尝试。目标URL={}，当前URL={}，异常={}",
                        attempt, url, currentUrl, e.getMessage());
                if (isSecurityCheckUrl(currentUrl)) {
                    assertNoSecurityCheck();
                }
                if (isJobSearchPage(currentUrl)) {
                    return;
                }
                lastError = new RuntimeException("Boss搜索页导航失败: " + e.getMessage(), e);
            }

            syncSearchUrlFromCurrentPage();
            assertNoSecurityCheck();
            switchToExistingSearchPage();
            if (isJobSearchPage()) {
                return;
            }

            String currentUrl = getCurrentUrl();
            if (isBossHomePage(currentUrl) && shouldPreferHomeSearch(url) && searchFromBossHome(url)) {
                return;
            }
            log.warn("Boss搜索页导航后未停留在职位列表页，第{}次尝试强制跳转。目标URL={}，当前URL={}",
                    attempt, url, currentUrl);

            try {
                page.evaluate("targetUrl => window.location.replace(targetUrl)", url);
                PlaywrightUtil.sleep(1);
            } catch (Exception e) {
                log.debug("Boss搜索页强制跳转失败: {}", e.getMessage());
                lastError = new RuntimeException("Boss搜索页强制跳转失败: " + e.getMessage(), e);
            }

            syncSearchUrlFromCurrentPage();
            assertNoSecurityCheck();
            switchToExistingSearchPage();
            if (isJobSearchPage()) {
                return;
            }
            currentUrl = getCurrentUrl();
            if (isBossHomePage(currentUrl) && shouldPreferHomeSearch(url) && searchFromBossHome(url)) {
                return;
            }
        }

        assertOnSearchPage();
        if (lastError != null) {
            throw lastError;
        }
        throw new RuntimeException(SEARCH_PAGE_MESSAGE + " 当前页面：" + getCurrentUrl());
    }

    private void assertNoSecurityCheck() {
        if (!isSecurityCheckPage()) {
            return;
        }
        syncSearchUrlFromCurrentPage();
        waitForSecurityCheckResolved();
    }

    private boolean isSecurityCheckPage() {
        String url = getCurrentUrl();
        return isSecurityCheckUrl(url);
    }

    private void assertOnSearchPage() {
        String url = getCurrentUrl();
        if (url == null || url.isBlank()) {
            return;
        }
        if (isSecurityCheckUrl(url) || isJobSearchPage(url)) {
            return;
        }
        if (switchToExistingSearchPage()) {
            return;
        }
        if (url.contains("zhipin.com")) {
            throw new RuntimeException(SEARCH_PAGE_MESSAGE + " 当前页面：" + url);
        }
    }

    private boolean isJobSearchPage() {
        return isJobSearchPage(getCurrentUrl());
    }

    private boolean isJobSearchPage(String url) {
        try {
            return url != null && SEARCH_PAGE_PATHS.stream().anyMatch(url::contains);
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean isBossHomePage(String url) {
        if (url == null || url.isBlank() || !url.contains("zhipin.com")) {
            return false;
        }
        if (url.contains("/web/")) {
            return false;
        }
        return url.startsWith("https://www.zhipin.com/");
    }

    private boolean searchFromBossHome(String url) {
        String keyword = extractQueryParam(url, "query");
        if (keyword == null || keyword.isBlank()) {
            log.warn("Boss首页兜底搜索失败：未能从目标URL提取关键词，目标URL={}", url);
            return false;
        }
        try {
            Set<Page> knownPages = new HashSet<>(page.context().pages());
            Locator input = page.locator("input[placeholder*='搜索职位'], input[placeholder*='搜索职位、公司'], input[placeholder*='搜索职位、公司']").first();
            if (input.count() == 0) {
                log.warn("Boss首页兜底搜索失败：未找到首页搜索输入框，当前页面={}", getCurrentUrl());
                return false;
            }
            input.click();
            input.fill(keyword);

            Locator searchButton = page.locator("//button[contains(., '搜索')] | //a[contains(., '搜索')]").first();
            if (searchButton.count() > 0) {
                try {
                    searchButton.click(new Locator.ClickOptions().setNoWaitAfter(true));
                } catch (Exception e) {
                    log.debug("Boss首页点击搜索后页面开始跳转，继续等待结果页: {}", e.getMessage());
                }
            } else {
                try {
                    input.press("Enter");
                } catch (Exception e) {
                    log.debug("Boss首页回车搜索后页面开始跳转，继续等待结果页: {}", e.getMessage());
                }
            }

            long deadline = System.currentTimeMillis() + 8_000;
            while (System.currentTimeMillis() < deadline) {
                switchToNewlyOpenedBossPage(knownPages);
                syncSearchUrlFromCurrentPage();
                String currentUrl = getCurrentUrl();
                if (isSecurityCheckUrl(currentUrl) || isJobSearchPage(currentUrl)) {
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
            assertNoSecurityCheck();
            switchToExistingSearchPage();
            if (!isJobSearchPage()) {
                log.warn("Boss首页兜底搜索后仍未进入结果页，当前页面={}", getCurrentUrl());
            }
            return isJobSearchPage();
        } catch (Exception e) {
            log.warn("Boss首页兜底搜索失败: {}", e.getMessage());
            return false;
        }
    }

    private boolean shouldPreferHomeSearch(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        if (url.contains("_security_check=")) {
            return false;
        }
        return url.contains("/web/geek/job");
    }

    private String extractQueryParam(String url, String key) {
        try {
            URL parsedUrl = new URL(url);
            String query = parsedUrl.getQuery();
            if (query == null || query.isBlank()) {
                return null;
            }
            for (String part : query.split("&")) {
                int idx = part.indexOf('=');
                if (idx <= 0) {
                    continue;
                }
                String paramKey = URLDecoder.decode(part.substring(0, idx), StandardCharsets.UTF_8);
                if (!key.equals(paramKey)) {
                    continue;
                }
                return URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isSecurityCheckUrl(String url) {
        if (url == null) {
            return false;
        }
        return url.contains("/web/passport/zp/security.html")
                || url.contains("/web/passport/zp/verify.html")
                || url.contains("/web/common/security-check.html")
                || url.contains("/web/user/safe/verify-slider");
    }

    private boolean isSecurityGuardedSearchUrl(String url) {
        return isJobSearchPage(url) && url != null && url.contains("_security_check=");
    }

    private String getCurrentUrl() {
        return getPageUrl(page);
    }

    private String getPageUrl(Page targetPage) {
        try {
            return targetPage != null ? targetPage.url() : "";
        } catch (Exception ignored) {
        }
        return "";
    }

    private String normalizeSearchUrl(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        int queryIndex = url.indexOf('?');
        if (queryIndex < 0 || queryIndex >= url.length() - 1) {
            return url;
        }
        String base = url.substring(0, queryIndex);
        String query = url.substring(queryIndex + 1);
        List<String> retained = new ArrayList<>();
        for (String part : query.split("&")) {
            if (part == null || part.isBlank()) {
                continue;
            }
            int separator = part.indexOf('=');
            String key = separator >= 0 ? part.substring(0, separator) : part;
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(key, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                decodedKey = key;
            }
            if ("_security_check".equals(decodedKey)) {
                continue;
            }
            retained.add(part);
        }
        return retained.isEmpty() ? base : base + "?" + String.join("&", retained);
    }

    private boolean hasJobDetailLinks() {
        if (!isJobSearchPage()) {
            return false;
        }
        try {
            Locator resultRoot = getSearchResultRootLocator();
            if (resultRoot.count() == 0) {
                return false;
            }
            return resultRoot.first().locator(JOB_DETAIL_LINK_SELECTOR).count() > 0;
        } catch (Exception ignored) {
        }
        return false;
    }

    private Locator getJobCardsLocator() {
        Locator resultRoot = getSearchResultRootLocator();
        if (resultRoot.count() == 0) {
            return page.locator(JOB_CARD_SELECTOR);
        }
        try {
            Locator oldCards = resultRoot.first().locator("li.job-card-box");
            if (oldCards.count() > 0) {
                return oldCards;
            }
        } catch (Exception ignored) {
        }
        try {
            Locator fallbackCards = resultRoot.first()
                    .locator("xpath=.//a[contains(@href,'/job_detail/')]/ancestor::div[contains(@class,'sub-li')][1]");
            if (fallbackCards.count() > 0) {
                return fallbackCards;
            }
        } catch (Exception ignored) {
        }
        return page.locator(JOB_CARD_SELECTOR);
    }

    private Locator getSearchResultRootLocator() {
        return page.locator(SEARCH_RESULT_ROOT_SELECTOR);
    }

    private boolean isCompatibleSearchUrl(String candidateUrl, String expectedUrl) {
        String normalizedCandidate = normalizeSearchUrl(candidateUrl);
        String normalizedExpected = normalizeSearchUrl(expectedUrl);
        if (normalizedExpected == null || normalizedExpected.isBlank()) {
            return true;
        }
        if (normalizedCandidate != null && normalizedCandidate.equals(normalizedExpected)) {
            return true;
        }
        String candidateQuery = extractQueryParam(normalizedCandidate, "query");
        String expectedQuery = extractQueryParam(normalizedExpected, "query");
        if (!Objects.equals(candidateQuery, expectedQuery)) {
            return false;
        }
        String candidateCity = extractQueryParam(normalizedCandidate, "city");
        String expectedCity = extractQueryParam(normalizedExpected, "city");
        return Objects.equals(candidateCity, expectedCity);
    }

    private boolean isEmptyJobResultPage() {
        try {
            Locator root = page.locator(JOB_RECOMMEND_RESULT_SELECTOR);
            if (root.count() == 0 || !root.first().isVisible()) {
                return false;
            }
            if (hasJobDetailLinks()) {
                return false;
            }
            String text = root.first().innerText();
            return text == null || text.isBlank() || text.contains("暂无数据");
        } catch (Exception ignored) {
        }
        return false;
    }

    private void syncSearchUrlFromCurrentPage() {
        String url = getCurrentUrl();
        if (isJobSearchPage(url)) {
            String normalized = normalizeSearchUrl(url);
            if (isCompatibleSearchUrl(normalized, currentSearchUrl)) {
                currentSearchUrl = normalized;
            }
            return;
        }
        if (!isSecurityCheckUrl(url)) {
            return;
        }
        String callbackUrl = extractQueryParam(url, "callbackUrl");
        if (isJobSearchPage(callbackUrl)) {
            String normalized = normalizeSearchUrl(callbackUrl);
            if (isCompatibleSearchUrl(normalized, currentSearchUrl)) {
                currentSearchUrl = normalized;
            }
        }
    }

    private void recoverSecurityGuardedSearchPage(String guardedUrl) {
        String targetUrl = currentSearchUrl;
        if (targetUrl == null || targetUrl.isBlank()) {
            targetUrl = normalizeSearchUrl(guardedUrl);
        } else {
            targetUrl = normalizeSearchUrl(targetUrl);
        }
        if (targetUrl == null || targetUrl.isBlank()) {
            return;
        }

        log.info("Boss结果页仍带安全校验参数，尝试恢复真实结果页。当前页面：{}，目标页面：{}", guardedUrl, targetUrl);
        try {
            page.navigate(targetUrl, new Page.NavigateOptions()
                    .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                    .setTimeout(15_000));
        } catch (Exception e) {
            log.warn("Boss恢复真实结果页失败，目标URL={}，当前URL={}，异常={}",
                    targetUrl, getCurrentUrl(), e.getMessage());
        }

        syncSearchUrlFromCurrentPage();
        assertNoSecurityCheck();
        switchToExistingSearchPage();

        if (isBossHomePage(getCurrentUrl()) && shouldPreferHomeSearch(targetUrl)) {
            searchFromBossHome(targetUrl);
        }
    }

    private void waitForSecurityCheckResolved() {
        progressCallback.accept(SECURITY_CHECK_WAITING_MESSAGE, 0, 0);
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                throw new RuntimeException("用户取消投递");
            }
            PlaywrightUtil.sleep(1);
            syncSearchUrlFromCurrentPage();
            if (!isSecurityCheckPage()) {
                progressCallback.accept(SECURITY_CHECK_RESOLVED_MESSAGE, 0, 0);
                if (switchToExistingSearchPage()) {
                    return;
                }
                if (!isJobSearchPage() && currentSearchUrl != null && !currentSearchUrl.isBlank()) {
                    log.info("Boss安全校验通过后，重新进入职位搜索页: {}", currentSearchUrl);
                    if (isBossHomePage(getCurrentUrl()) && searchFromBossHome(currentSearchUrl)) {
                        return;
                    }
                    navigateToSearchPage(currentSearchUrl);
                    switchToExistingSearchPage();
                }
                return;
            }
        }
        throw new RuntimeException(SECURITY_CHECK_MESSAGE);
    }

    private void waitForSliderVerify(Page page) {
        String SLIDER_URL = "https://www.zhipin.com/web/user/safe/verify-slider";
        // 最多等待5分钟（防呆，防止死循环）
        long start = System.currentTimeMillis();
        while (true) {
            String url = page.url();
            if (url != null && url.startsWith(SLIDER_URL)) {
                progressCallback.accept("请手动完成Boss直聘滑块验证，通过后在控制台回车继续...", 0, 0);
                System.out.println("\n【滑块验证】请手动完成Boss直聘滑块验证，通过后在控制台回车继续…");
                try {
                    System.in.read();
                } catch (Exception e) {
                    log.error("等待滑块验证输入异常: {}", e.getMessage());
                }
                PlaywrightUtil.sleep(1);
                // 验证通过后页面url会变，循环再检测一次
                continue;
            }
            if ((System.currentTimeMillis() - start) > 5 * 60 * 1000) {
                throw new RuntimeException("滑块验证超时！");
            }
            break;
        }
    }


    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (Exception e) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
