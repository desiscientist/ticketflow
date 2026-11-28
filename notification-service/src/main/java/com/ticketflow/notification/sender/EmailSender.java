package com.ticketflow.notification.sender;

/** Port for outgoing email. Swap LoggingEmailSender for an SMTP or SES implementation in production. */
public interface EmailSender {

    void send(String to, String subject, String body);
}
