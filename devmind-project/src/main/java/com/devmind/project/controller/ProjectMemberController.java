package com.devmind.project.controller;

import com.devmind.project.ProjectMemberService;
import com.devmind.project.dto.ProjectMemberRequest;
import com.devmind.project.dto.ProjectMemberView;
import com.devmind.project.dto.TransferOwnerRequest;
import com.devmind.project.dto.VisibilityRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-62 FR-02 项目成员管理端点：成员增删/角色变更/负责人转让/可见性切换。
 * 授权 = 引擎 project.members.manage（成员可写）+ Service 内 OWNER/ADMIN 细化。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectMemberController {

    private final ProjectMemberService memberService;

    public ProjectMemberController(ProjectMemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping("/{id}/members")
    public List<ProjectMemberView> list(@PathVariable String id) {
        return memberService.list(id);
    }

    @PostMapping("/{id}/members")
    public ProjectMemberView add(@PathVariable String id, @RequestBody ProjectMemberRequest req) {
        return memberService.add(id, req);
    }

    @PutMapping("/{id}/members/{username}")
    public ProjectMemberView updateRole(@PathVariable String id, @PathVariable String username,
                                        @RequestBody ProjectMemberRequest req) {
        return memberService.updateRole(id, username, req);
    }

    @DeleteMapping("/{id}/members/{username}")
    public void remove(@PathVariable String id, @PathVariable String username) {
        memberService.remove(id, username);
    }

    @PostMapping("/{id}/transfer-owner")
    public ProjectMemberView transferOwner(@PathVariable String id, @RequestBody TransferOwnerRequest req) {
        return memberService.transferOwner(id, req.username());
    }

    @PutMapping("/{id}/visibility")
    public VisibilityRequest updateVisibility(@PathVariable String id, @RequestBody VisibilityRequest req) {
        return memberService.updateVisibility(id, req);
    }
}
