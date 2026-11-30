package io.github.kalpak44.workspacedai.api.mail;

import java.util.List;

/**
 * @param replyTo where replies go instead of the sender; null sends them to the sender
 * @param text the body, as plain text, for a client that shows no HTML
 * @param html the same body formatted; null sends plain text alone
 * @param images what the HTML shows from inside the mail rather than from a URL
 */
public record MailerMail(
    MailerAddress from,
    List<MailerAddress> to,
    MailerAddress replyTo,
    String subject,
    String text,
    String html,
    List<MailerInlineImage> images) {}
