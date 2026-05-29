package com.example.lolteambackend.entity;

public class AssignmentChampionHistoryEntity {

    private Long id;
    private String assignmentGroupId;
    private Long gameNo;
    private Long championId;
    private String championName;

    public Long getId() {
        return id;
    }

    public String getAssignmentGroupId() {
        return assignmentGroupId;
    }

    public void setAssignmentGroupId(String assignmentGroupId) {
        this.assignmentGroupId = assignmentGroupId;
    }

    public Long getGameNo() {
        return gameNo;
    }

    public void setGameNo(Long gameNo) {
        this.gameNo = gameNo;
    }

    public Long getChampionId() {
        return championId;
    }

    public void setChampionId(Long championId) {
        this.championId = championId;
    }

    public String getChampionName() {
        return championName;
    }

    public void setChampionName(String championName) {
        this.championName = championName;
    }
}