package com.devmind.project.notification;

import com.devmind.auth.IdentityService;
import com.devmind.auth.model.UserEntity;
import com.devmind.auth.repo.UserRepository;
import com.devmind.common.notification.NotificationAudienceProvider;
import com.devmind.project.repo.ProjectMemberRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * CAP-127 通知接收人解析实现：项目成员取 {@code project_members}，平台管理员取有效 ADMIN 账号。
 * 只返回可接收站内通知的真实用户（ACTIVE、非系统身份 {@code local}），去重保序。
 */
@Component
public class NotificationAudienceAdapter implements NotificationAudienceProvider {

    private final ProjectMemberRepository memberRepo;
    private final IdentityService identityService;
    private final UserRepository userRepo;

    public NotificationAudienceAdapter(ProjectMemberRepository memberRepo,
                                       IdentityService identityService,
                                       UserRepository userRepo) {
        this.memberRepo = memberRepo;
        this.identityService = identityService;
        this.userRepo = userRepo;
    }

    @Override
    public List<String> projectMembers(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return List.of();
        }
        Set<String> users = new LinkedHashSet<>();
        memberRepo.findByProjectId(projectId).forEach(m -> {
            String username = m.getUserId();
            if (isReceivable(username)) {
                users.add(username);
            }
        });
        return new ArrayList<>(users);
    }

    @Override
    public List<String> admins() {
        return userRepo.findAll().stream()
                .filter(u -> UserEntity.ROLE_ADMIN.equals(u.getRole()) && u.isActive())
                .map(UserEntity::getUsername)
                .filter(u -> u != null && !u.isBlank() && !IdentityService.LOCAL_USER.equals(u))
                .distinct()
                .toList();
    }

    /** 可接收：非系统身份 local 且用户存在且 ACTIVE（已删除/停用账号不投递）。 */
    private boolean isReceivable(String username) {
        if (username == null || username.isBlank() || IdentityService.LOCAL_USER.equals(username)) {
            return false;
        }
        return identityService.user(username).filter(UserEntity::isActive).isPresent();
    }
}
