package io.github.kalpak44.workspacedai.api.collaborator;

import java.util.List;
import java.util.UUID;

record CollaboratorServiceRows(
    UUID owner, List<CollaboratorEntity> collaborators, List<InvitationEntity> invitations) {}
