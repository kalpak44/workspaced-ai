package io.github.kalpak44.workspacedai.api.events;

import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.Repository;

public interface VmConnectionRepository extends Repository<VmConnectionEntity, UUID> {
  List<VmConnectionEntity> findAllBy(Pageable page);
}
