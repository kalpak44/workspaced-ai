package io.github.kalpak44.workspacedai.agenthub.tunnel;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The other instances of this app, which a call is carried through when the VM's workers connected
 * to one of them instead.
 *
 * @param service a headless Service's name, which resolves to the address of every ready instance;
 *     blank runs alone, with no peers
 * @param self this instance's own address, left out of what the service resolves to
 * @param port the port every instance serves on
 * @param timeout how long connecting to a peer, or asking it for a VM's workers, may take
 */
@ConfigurationProperties("workspaced.agent-hub.peers")
public record PeerProperties(
    @DefaultValue("") String service,
    @DefaultValue("") String self,
    @DefaultValue("8080") int port,
    @DefaultValue("2s") Duration timeout) {}
