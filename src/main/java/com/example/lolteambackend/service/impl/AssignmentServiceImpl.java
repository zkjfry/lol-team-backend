package com.example.lolteambackend.service.impl;

import com.example.lolteambackend.dto.AssignRequest;
import com.example.lolteambackend.dto.AssignResponse;
import com.example.lolteambackend.dto.AssignedPlayerDto;
import com.example.lolteambackend.dto.ChampionPoolDto;
import com.example.lolteambackend.dto.PlayerInputDto;
import com.example.lolteambackend.service.AssignmentService;
import com.example.lolteambackend.service.ChampionService;
import org.springframework.stereotype.Service;
import com.example.lolteambackend.dao.AssignmentHistoryDao;
import com.example.lolteambackend.dao.PlayerLaneWeightDao;
import com.example.lolteambackend.entity.PlayerLaneWeightEntity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.Map;

@Service
public class AssignmentServiceImpl implements AssignmentService {

    private static final List<String> LANES = List.of("TOP", "JUNGLE", "MID", "ADC", "SUPPORT");

    private final ChampionService championService;
    private final AssignmentHistoryDao assignmentHistoryDao;
    private final PlayerLaneWeightDao playerLaneWeightDao;
    private final Random random = new Random();

    public AssignmentServiceImpl(
            ChampionService championService,
            AssignmentHistoryDao assignmentHistoryDao,
            PlayerLaneWeightDao playerLaneWeightDao
    ) {
        this.championService = championService;
        this.assignmentHistoryDao = assignmentHistoryDao;
        this.playerLaneWeightDao = playerLaneWeightDao;
    }

    @Override
    public AssignResponse assign(AssignRequest request) {
        validateRequest(request);

        String assignmentGroupId = defaultIfBlank(request.getAssignmentGroupId(), "default-room");
        String region = defaultIfBlank(request.getRegion(), "Korea");
        String tier = defaultIfBlank(request.getTier(), "Emerald+");
        String queue = defaultIfBlank(request.getQueue(), "ranked");

        List<ChampionPoolDto> championPool = championService.getChampionPool(region, tier, queue);

        if (championPool.size() < 10) {
            throw new IllegalArgumentException("英雄池数量不足，当前英雄数: " + championPool.size());
        }

        List<Long> recentChampionIds = assignmentHistoryDao.selectRecentChampionIds(
                assignmentGroupId,
                2
        );

        Set<Long> bannedChampionIds = new HashSet<>(recentChampionIds);

        for (int attempt = 0; attempt < 1000; attempt++) {
            try {
                AssignResponse response = tryAssignOnce(
                        assignmentGroupId,
                        request.getPlayers(),
                        championPool,
                        bannedChampionIds
                );

                if (isDamageCompositionValid(response.getRedTeam())
                        && isDamageCompositionValid(response.getBlueTeam())) {

                    Long gameNo = assignmentHistoryDao.selectNextGameNo(assignmentGroupId);

                    List<AssignedPlayerDto> allAssignedPlayers = new ArrayList<>();
                    allAssignedPlayers.addAll(response.getRedTeam());
                    allAssignedPlayers.addAll(response.getBlueTeam());

                    assignmentHistoryDao.insertHistoryBatch(
                            assignmentGroupId,
                            gameNo,
                            allAssignedPlayers
                    );

                    assignmentHistoryDao.deleteOldHistory(assignmentGroupId, 3);

                    updatePlayerLaneWeights(assignmentGroupId, allAssignedPlayers);

                    return response;
                }
            } catch (RuntimeException ignored) {
                // 当前随机方案失败，继续尝试
            }
        }

        throw new IllegalArgumentException("无法找到满足队伍、分路、英雄唯一、最近两把英雄不重复、伤害类型约束的分配结果");
    }

    private AssignResponse tryAssignOnce(
            String assignmentGroupId,
            List<PlayerInputDto> players,
            List<ChampionPoolDto> championPool,
            Set<Long> bannedChampionIds
    ) {
        List<PlayerInputDto> shuffled = new ArrayList<>(players);
        Collections.shuffle(shuffled, random);

        List<PlayerInputDto> redPlayers = new ArrayList<>();
        List<PlayerInputDto> bluePlayers = new ArrayList<>();
        List<PlayerInputDto> freePlayers = new ArrayList<>();

        for (PlayerInputDto player : shuffled) {
            String fixedTeam = normalizeTeam(player.getFixedTeam());

            if ("RED".equals(fixedTeam)) {
                redPlayers.add(player);
            } else if ("BLUE".equals(fixedTeam)) {
                bluePlayers.add(player);
            } else {
                freePlayers.add(player);
            }
        }

        if (redPlayers.size() > 5) {
            throw new IllegalArgumentException("固定红队人数超过 5");
        }

        if (bluePlayers.size() > 5) {
            throw new IllegalArgumentException("固定蓝队人数超过 5");
        }

        Collections.shuffle(freePlayers, random);

        for (PlayerInputDto player : freePlayers) {
            if (redPlayers.size() < 5 && bluePlayers.size() < 5) {
                if (random.nextBoolean()) {
                    redPlayers.add(player);
                } else {
                    bluePlayers.add(player);
                }
            } else if (redPlayers.size() < 5) {
                redPlayers.add(player);
            } else if (bluePlayers.size() < 5) {
                bluePlayers.add(player);
            }
        }

        if (redPlayers.size() != 5 || bluePlayers.size() != 5) {
            throw new IllegalArgumentException("分队失败");
        }

        Set<Long> usedChampionIds = new HashSet<>(bannedChampionIds);

        List<AssignedPlayerDto> redAssigned =
                assignLanesAndChampions(assignmentGroupId, "RED", redPlayers, championPool, usedChampionIds);

        List<AssignedPlayerDto> blueAssigned =
                assignLanesAndChampions(assignmentGroupId, "BLUE", bluePlayers, championPool, usedChampionIds);

        return new AssignResponse(redAssigned, blueAssigned);
    }

    private List<AssignedPlayerDto> assignLanesAndChampions(
            String assignmentGroupId,
            String team,
            List<PlayerInputDto> players,
            List<ChampionPoolDto> championPool,
            Set<Long> usedChampionIds
    ) {
        List<PlayerInputDto> remainingPlayers = new ArrayList<>(players);
        List<String> remainingLanes = new ArrayList<>(LANES);
        List<AssignedPlayerDto> result = new ArrayList<>();

        // 1. 先处理固定分路：固定分路不走权重
        for (PlayerInputDto player : new ArrayList<>(remainingPlayers)) {
            String fixedLane = normalizeLane(player.getFixedLane());

            if (fixedLane == null) {
                continue;
            }

            if (!LANES.contains(fixedLane)) {
                throw new IllegalArgumentException("非法分路: " + fixedLane);
            }

            if (!remainingLanes.contains(fixedLane)) {
                throw new IllegalArgumentException("同一队存在重复固定分路: " + fixedLane);
            }

            ChampionPoolDto champion = pickChampionForLane(fixedLane, championPool, usedChampionIds);

            result.add(buildAssignedPlayer(team, player, fixedLane, champion));
            usedChampionIds.add(champion.getChampionId());

            remainingPlayers.remove(player);
            remainingLanes.remove(fixedLane);
        }

        // 2. 非固定分路：按每个玩家自己的 lane weight 抽
        Collections.shuffle(remainingPlayers, random);

        for (PlayerInputDto player : remainingPlayers) {
            if (remainingLanes.isEmpty()) {
                throw new IllegalArgumentException("没有剩余分路可分配");
            }

            String lane = pickLaneByPlayerWeight(
                    assignmentGroupId,
                    player.getName(),
                    remainingLanes
            );

            ChampionPoolDto champion = pickChampionForLane(lane, championPool, usedChampionIds);

            result.add(buildAssignedPlayer(team, player, lane, champion));
            usedChampionIds.add(champion.getChampionId());

            remainingLanes.remove(lane);
        }

        result.sort((a, b) -> Integer.compare(
                LANES.indexOf(a.getLane()),
                LANES.indexOf(b.getLane())
        ));

        return result;
    }

    private ChampionPoolDto pickChampionForLane(
            String lane,
            List<ChampionPoolDto> championPool,
            Set<Long> usedChampionIds
    ) {
        List<ChampionPoolDto> candidates = championPool.stream()
                .filter(x -> !usedChampionIds.contains(x.getChampionId()))
                .filter(x -> lane.equals(x.getPrimaryLane()) || lane.equals(x.getSecondaryLane()))
                .filter(x -> x.getDamageType() != null)
                .filter(x -> !"UNKNOWN".equalsIgnoreCase(x.getDamageType()))
                .collect(Collectors.toCollection(ArrayList::new));

        // 你现在 damage_type 还没全部填完，所以先 fallback 允许 UNKNOWN
        if (candidates.isEmpty()) {
            candidates = championPool.stream()
                    .filter(x -> !usedChampionIds.contains(x.getChampionId()))
                    .filter(x -> lane.equals(x.getPrimaryLane()) || lane.equals(x.getSecondaryLane()))
                    .collect(Collectors.toCollection(ArrayList::new));
        }

        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("没有可用于分路 " + lane + " 的英雄");
        }

        return candidates.get(random.nextInt(candidates.size()));
    }

    private int safeWeight(Integer value) {
        return value == null ? 20 : Math.max(value, 0);
    }

    private String pickLaneByPlayerWeight(
            String assignmentGroupId,
            String playerName,
            List<String> availableLanes
    ) {
        playerLaneWeightDao.insertDefaultIfAbsent(assignmentGroupId, playerName);

        PlayerLaneWeightEntity weight = playerLaneWeightDao.selectByGroupAndPlayer(
                assignmentGroupId,
                playerName
        );

        Map<String, Integer> laneWeights = new HashMap<>();
        laneWeights.put("TOP", safeWeight(weight.getTopWeight()));
        laneWeights.put("JUNGLE", safeWeight(weight.getJungleWeight()));
        laneWeights.put("MID", safeWeight(weight.getMidWeight()));
        laneWeights.put("ADC", safeWeight(weight.getAdcWeight()));
        laneWeights.put("SUPPORT", safeWeight(weight.getSupportWeight()));

        int total = 0;
        for (String lane : availableLanes) {
            total += laneWeights.getOrDefault(lane, 0);
        }

        if (total <= 0) {
            return availableLanes.get(random.nextInt(availableLanes.size()));
        }

        int r = random.nextInt(total) + 1;
        int cumulative = 0;

        for (String lane : availableLanes) {
            cumulative += laneWeights.getOrDefault(lane, 0);

            if (r <= cumulative) {
                return lane;
            }
        }

        return availableLanes.get(availableLanes.size() - 1);
    }

    private void updatePlayerLaneWeights(
            String assignmentGroupId,
            List<AssignedPlayerDto> assignedPlayers
    ) {
        for (AssignedPlayerDto player : assignedPlayers) {
            String playerName = player.getPlayerName();
            String assignedLane = player.getLane();

            playerLaneWeightDao.insertDefaultIfAbsent(assignmentGroupId, playerName);

            PlayerLaneWeightEntity current = playerLaneWeightDao.selectByGroupAndPlayer(
                    assignmentGroupId,
                    playerName
            );

            Map<String, Integer> weights = new HashMap<>();
            weights.put("TOP", safeWeight(current.getTopWeight()));
            weights.put("JUNGLE", safeWeight(current.getJungleWeight()));
            weights.put("MID", safeWeight(current.getMidWeight()));
            weights.put("ADC", safeWeight(current.getAdcWeight()));
            weights.put("SUPPORT", safeWeight(current.getSupportWeight()));

            String newLastLane1 = assignedLane;
            String newLastLane2 = current.getLastLane1();
            String newLastLane3 = current.getLastLane2();

            boolean threeSameInARow =
                    assignedLane != null
                            && assignedLane.equals(current.getLastLane1())
                            && assignedLane.equals(current.getLastLane2());

            if (threeSameInARow) {
                // 第三次连续同一个位置：该位置归零，其他四个位置 +1
                weights.put(assignedLane, 0);

                for (String lane : LANES) {
                    if (!lane.equals(assignedLane)) {
                        weights.put(lane, weights.get(lane) + 1);
                    }
                }
            } else {
                // 正常规则：本次位置 -8，其他位置 +2
                for (String lane : LANES) {
                    if (lane.equals(assignedLane)) {
                        weights.put(lane, Math.max(0, weights.get(lane) - 8));
                    } else {
                        weights.put(lane, weights.get(lane) + 2);
                    }
                }
            }

            normalizeWeightsTo100(weights);

            playerLaneWeightDao.updateAfterAssignedLane(
                    assignmentGroupId,
                    playerName,
                    weights.get("TOP"),
                    weights.get("JUNGLE"),
                    weights.get("MID"),
                    weights.get("ADC"),
                    weights.get("SUPPORT"),
                    newLastLane1,
                    newLastLane2,
                    newLastLane3
            );
        }
    }

    private void normalizeWeightsTo100(Map<String, Integer> weights) {
        int total = 0;

        for (String lane : LANES) {
            total += weights.getOrDefault(lane, 0);
        }

        if (total == 100) {
            return;
        }

        int diff = 100 - total;

        // 优先把差值加到当前最高的非零位置
        String targetLane = LANES.get(0);

        for (String lane : LANES) {
            if (weights.getOrDefault(lane, 0) > weights.getOrDefault(targetLane, 0)) {
                targetLane = lane;
            }
        }

        weights.put(targetLane, Math.max(0, weights.getOrDefault(targetLane, 0) + diff));
    }

    private AssignedPlayerDto buildAssignedPlayer(
            String team,
            PlayerInputDto player,
            String lane,
            ChampionPoolDto champion
    ) {
        AssignedPlayerDto dto = new AssignedPlayerDto();
        dto.setPlayerName(player.getName());
        dto.setTeam(team);
        dto.setLane(lane);
        dto.setChampionId(champion.getChampionId());
        dto.setChampionName(champion.getChampionName());
        dto.setDamageType(champion.getDamageType());
        return dto;
    }

    private boolean isDamageCompositionValid(List<AssignedPlayerDto> team) {
        long adCount = team.stream()
                .filter(x -> "AD".equalsIgnoreCase(x.getDamageType()))
                .count();

        long apCount = team.stream()
                .filter(x -> "AP".equalsIgnoreCase(x.getDamageType()))
                .count();

        return adCount <= 3 && apCount <= 3;
    }

    private void validateRequest(AssignRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求不能为空");
        }

        if (request.getPlayers() == null || request.getPlayers().size() != 10) {
            throw new IllegalArgumentException("必须传入 10 个玩家");
        }

        Set<String> names = new HashSet<>();

        for (PlayerInputDto player : request.getPlayers()) {
            if (player.getName() == null || player.getName().trim().isEmpty()) {
                throw new IllegalArgumentException("玩家名不能为空");
            }

            String name = player.getName().trim();

            if (!names.add(name)) {
                throw new IllegalArgumentException("玩家名重复: " + name);
            }
        }
    }

    private String normalizeTeam(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }

        String v = value.trim().toUpperCase(Locale.ROOT);

        if ("RED".equals(v) || "红队".equals(value.trim())) {
            return "RED";
        }

        if ("BLUE".equals(v) || "蓝队".equals(value.trim())) {
            return "BLUE";
        }

        return null;
    }

    private String normalizeLane(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }

        String v = value.trim().toUpperCase(Locale.ROOT);

        switch (v) {
            case "TOP":
            case "上路":
                return "TOP";
            case "JUNGLE":
            case "JUG":
            case "打野":
                return "JUNGLE";
            case "MID":
            case "中路":
                return "MID";
            case "ADC":
            case "AD":
            case "下路":
                return "ADC";
            case "SUPPORT":
            case "SUP":
            case "辅助":
                return "SUPPORT";
            default:
                return null;
        }
    }

    private String defaultIfBlank(String value, String defaultValue) {
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }

        return value.trim();
    }
}