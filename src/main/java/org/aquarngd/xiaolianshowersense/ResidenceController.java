package org.aquarngd.xiaolianshowersense;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.aquarngd.xiaolianshowersense.data.WasherStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.rowset.SqlRowSet;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@ComponentScan("org.aquarngd.xiaolianshowersense")
@Component
public class ResidenceController {

    Logger logger;

    final
    JdbcTemplate jdbcTemplate;

    final
    XiaolianWebPortal webPortal;

    private final Integer[] supportedResidenceBuildingsId = new Integer[]{759935};

    public volatile boolean shouldUpdateAnalysis = false;
    private final XiaolianAnalysis xiaolianAnalysis;

    public ResidenceController(JdbcTemplate jdbcTemplate, XiaolianWebPortal webPortal, XiaolianAnalysis xiaolianAnalysis) {
        logger = LoggerFactory.getLogger(ResidenceController.class);
        this.jdbcTemplate = jdbcTemplate;
        this.webPortal = webPortal;
        this.xiaolianAnalysis = xiaolianAnalysis;
    }


    public void setupResidenceIndex(int buildingId) {
        JSONObject residenceInfo = webPortal.sendPostRequest("https://netapi.xiaolianhb.com/m/choose/stu/residence/bathroom/byBuilding",
                XiaolianWebPortal.buildIndexResidenceRequest(buildingId),
                "https://netapi.xiaolianhb.com/2020042916153901/4.9.2.0/m/choose/stu/residence/bathroom/byBuilding");
        logger.info("get residences data: {}", residenceInfo.toJSONString());
        residenceInfo = residenceInfo.getJSONObject("data").getJSONArray("residences").getJSONObject(0);
        jdbcTemplate.update("INSERT INTO `residenceIndex` (residenceId, floorId, buildingId, name) VALUES (?, ?, ?, ?)",
                residenceInfo.getInteger("id"),
                residenceInfo.getInteger("parentId"),
                buildingId,
                residenceInfo.getString("fullName"));
    }

    public void setupAllSupportedResidenceIndex() {
        for (int buildingId : supportedResidenceBuildingsId) {
            setupResidenceIndex(buildingId);
        }
    }

    private void checkResidenceIndex(int residenceId, int buildingId) {
        String sql = "SELECT residenceId FROM residenceIndex WHERE residenceId = ? LIMIT 1";
        SqlRowSet sqlRowSet = jdbcTemplate.queryForRowSet(sql, residenceId);
        if (!sqlRowSet.next()) {
            setupResidenceIndex(buildingId);
        }
    }

    private void updateShower(JSONObject deviceObject, int residenceId) {
        WasherStatus deviceStatus = WasherStatus.valueOf(deviceObject.getInteger("deviceStatus"));
        int deviceId = deviceObject.getInteger("deviceId");
        // 设备身份是 (residenceId, displayNo)：换机后 deviceId 会变，但 displayNo 不变
        int displayNo = deviceObject.getInteger("dispNo");
        SqlRowSet rs = jdbcTemplate.queryForRowSet("SELECT status,lastUsedTime FROM showers WHERE residenceId=? and displayNo =?", residenceId, displayNo);
        if (rs.next()) {
            WasherStatus lastStatus = WasherStatus.valueOf(rs.getByte("status"));
            if (lastStatus == WasherStatus.NOT_USING && deviceStatus == WasherStatus.USING) {
                xiaolianAnalysis.residencesLastUsedTime.get(residenceId).put(displayNo, System.currentTimeMillis());
                jdbcTemplate.update("UPDATE showers SET lastUsedTime = NOW() WHERE residenceId=? and displayNo =?", residenceId, displayNo);
                logger.info("sql: run sql update lastUsedTime at residenceId:{}, displayNo:{}", residenceId, displayNo);
            }
            if (lastStatus == WasherStatus.USING && deviceStatus == WasherStatus.NOT_USING) {
                long time = System.currentTimeMillis() - rs.getTimestamp("lastUsedTime").getTime();
                // 无论是否超时都要推进 lastWashTime，否则会留下"洗完时间早于开始洗时间"的脏数据；
                // 超过 1 小时的只当作异常值，不参与平均洗浴时间统计
                jdbcTemplate.update("UPDATE showers SET lastWashTime = NOW() WHERE residenceId=? and displayNo = ?", residenceId, displayNo);
                xiaolianAnalysis.residencesLastWashTime.get(residenceId).put(displayNo, System.currentTimeMillis());
                if (time <= 3600000L) {
                    SqlRowSet rrs = jdbcTemplate.queryForRowSet("SELECT avgWashCount,avgWashTime FROM `config` LIMIT 1");
                    rrs.next();
                    int count = rrs.getInt("avgWashCount");
                    long newAvgTime = (rrs.getLong("avgWashTime") * count + time) / (count + 1);
                    xiaolianAnalysis.averageWashTime = newAvgTime;
                    jdbcTemplate.update("UPDATE config SET avgWashTime = ?, avgWashCount = avgWashCount + 1 LIMIT 1", newAvgTime);
                    logger.info("sql: update avgWashTime");
                } else {
                    logger.warn("sql: wash time too long, excluded from average: {} ms", time);
                }
            }
            // deviceId / location 可能随换机变化，这里一并刷新
            jdbcTemplate.update("UPDATE showers SET deviceId = ?, location = ?, status = ? WHERE residenceId=? and displayNo = ?",
                    deviceId, deviceObject.getString("location"), deviceStatus.value(), residenceId, displayNo);
        } else {
            jdbcTemplate.update("INSERT INTO showers (residenceId,deviceId, location, status, lastUsedTime,lastWashTime, displayNo) VALUES (?,?, ?, ?, NOW(),NOW(), ?)",
                    residenceId,
                    deviceId,
                    deviceObject.getString("location"),
                    deviceStatus.value(),
                    displayNo);
            logger.info("sql: run sql insert into. residenceId:{}, displayNo:{}", residenceId, displayNo);
        }
    }

    private void updateResidence(JSONObject postBody, int residenceId, int buildingId) {
        JSONObject response = webPortal.sendPostRequest("https://netapi.xiaolianhb.com/m/net/stu/residence/listDevice",
                postBody,
                "https://netapi.xiaolianhb.com/2020042916153901/4.9.2.0/m/net/stu/residence/listDevice");
        JSONObject responseData = response == null ? null : response.getJSONObject("data");
        JSONArray deviceList = responseData == null ? null : responseData.getJSONArray("deviceInListInfo");
        if (deviceList == null) {
            logger.warn("no device list for residenceId={}, skip. response={}", residenceId, response);
            return;
        }
        if (!xiaolianAnalysis.residencesLastWashTime.containsKey(residenceId))
            xiaolianAnalysis.residencesLastWashTime.put(residenceId, new HashMap<>());
        if (!xiaolianAnalysis.residencesLastUsedTime.containsKey(residenceId))
            xiaolianAnalysis.residencesLastUsedTime.put(residenceId, new HashMap<>());
        logger.info("post http.");
        checkResidenceIndex(residenceId, buildingId);
        Set<Integer> currentDisplayNos = new HashSet<>();
        for (int i = 0; i < deviceList.size(); i++) {
            JSONObject deviceObject = deviceList.getJSONObject(i);
            currentDisplayNos.add(deviceObject.getInteger("dispNo"));
            updateShower(deviceObject, residenceId);
        }
        // 整台设备被撤掉时，该 displayNo 不会再出现在列表里，需要清掉
        if (!currentDisplayNos.isEmpty()) {
            removeStaleShowers(residenceId, currentDisplayNos);
        }
        if (shouldUpdateAnalysis) {
            xiaolianAnalysis.UpdateAnalysis(deviceList, residenceId);
        }
    }

    private void removeStaleShowers(int residenceId, Set<Integer> currentDisplayNos) {
        SqlRowSet sqlRowSet = jdbcTemplate.queryForRowSet("SELECT displayNo FROM showers WHERE residenceId = ?", residenceId);
        List<Integer> staleDisplayNos = new ArrayList<>();
        while (sqlRowSet.next()) {
            int displayNo = sqlRowSet.getInt("displayNo");
            if (!currentDisplayNos.contains(displayNo)) {
                staleDisplayNos.add(displayNo);
            }
        }
        for (int displayNo : staleDisplayNos) {
            jdbcTemplate.update("DELETE FROM showers WHERE residenceId = ? AND displayNo = ?", residenceId, displayNo);
            xiaolianAnalysis.residencesLastUsedTime.getOrDefault(residenceId, new HashMap<>()).remove(displayNo);
            xiaolianAnalysis.residencesLastWashTime.getOrDefault(residenceId, new HashMap<>()).remove(displayNo);
            logger.info("sql: remove stale shower, residenceId:{}, displayNo:{}", residenceId, displayNo);
        }
    }

    public synchronized void updateAllResidences() {
        logger.info("Update All Residences.");
        SqlRowSet sqlRowSet = jdbcTemplate.queryForRowSet("SELECT buildingId,residenceId,floorId FROM residenceIndex");
        while (sqlRowSet.next()) {
            updateResidence(
                    XiaolianWebPortal.buildUpdateWasherRequest(
                            sqlRowSet.getInt("buildingId"), sqlRowSet.getInt("residenceId"), sqlRowSet.getInt("floorId")),
                    sqlRowSet.getInt("residenceId"),
                    sqlRowSet.getInt("buildingId"));
        }
        if (shouldUpdateAnalysis) shouldUpdateAnalysis = false;
    }
}
