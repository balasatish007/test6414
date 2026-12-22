package com.bcbsa.custom.imap.notification.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.liferay.dispatch.executor.BaseDispatchTaskExecutor;
import com.liferay.dispatch.executor.DispatchTaskExecutor;
import com.liferay.dispatch.executor.DispatchTaskExecutorOutput;
import com.liferay.dispatch.executor.DispatchTaskStatus;
import com.liferay.dispatch.model.DispatchLog;
import com.liferay.dispatch.model.DispatchTrigger;
import com.liferay.dispatch.service.DispatchLogLocalService;
import com.liferay.dispatch.service.DispatchTriggerLocalService;
import com.liferay.portal.kernel.cluster.ClusterMasterExecutorUtil;
import com.liferay.portal.kernel.dao.orm.DynamicQuery;
import com.liferay.portal.kernel.dao.orm.QueryUtil;
import com.liferay.portal.kernel.dao.orm.RestrictionsFactoryUtil;
import com.liferay.portal.kernel.log.Log;
import com.liferay.portal.kernel.log.LogFactoryUtil;
import com.liferay.portal.kernel.pop.MessageListener;
import com.liferay.portal.kernel.util.GetterUtil;
import com.liferay.portal.kernel.util.PropsUtil;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.Session;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;

import org.apache.commons.io.IOUtils;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpPatch;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;

@Component(
    immediate = true,
    service = DispatchTaskExecutor.class,
    property = {
        "dispatch.task.executor.name=Custom Discussion IMAP Notifications",
        "dispatch.task.executor.type=Custom Discussion IMAP Notifications"
    }
)
public class CustomIMAPNotificationsScheduler extends BaseDispatchTaskExecutor {

    private static final Log _log = LogFactoryUtil.getLog(CustomIMAPNotificationsScheduler.class);

    // Executor type of this job, used to find its trigger for the startup cleanup
    private static final String EXECUTOR_TYPE = "Custom Discussion IMAP Notifications";


    /**
     * Clears stuck runs on startup.
     * If the server goes down in the middle of a run, the Dispatch log row stays IN_PROGRESS
     * and every later run gets cancelled ("Only one instance in progress is allowed").
     * Any IN_PROGRESS row that started before this JVM came up can't be a live run,
     * so mark it CANCELED.
     */
    @Activate
    protected void activate() {
        try {
            Date jvmStart = new Date(ManagementFactory.getRuntimeMXBean().getStartTime());

            // Get only this job's trigger. Filtering on executor type, not trigger name,
            // since the name is different in each environment.
            DynamicQuery triggerQuery = _dispatchTriggerLocalService.dynamicQuery();
            triggerQuery.add(RestrictionsFactoryUtil.eq("dispatchTaskExecutorType", EXECUTOR_TYPE));

            List<DispatchTrigger> triggers = _dispatchTriggerLocalService.dynamicQuery(
                    triggerQuery, QueryUtil.ALL_POS, QueryUtil.ALL_POS);

            for (DispatchTrigger trigger : triggers) {
                DynamicQuery dq = _dispatchLogLocalService.dynamicQuery();
                dq.add(RestrictionsFactoryUtil.eq("dispatchTriggerId", trigger.getDispatchTriggerId()));
                dq.add(RestrictionsFactoryUtil.eq("status", DispatchTaskStatus.IN_PROGRESS.getStatus()));
                dq.add(RestrictionsFactoryUtil.lt("startDate", jvmStart));

                List<DispatchLog> orphans = _dispatchLogLocalService.dynamicQuery(
                        dq, QueryUtil.ALL_POS, QueryUtil.ALL_POS);

                for (DispatchLog dispatchLog : orphans) {
                    dispatchLog.setStatus(DispatchTaskStatus.CANCELED.getStatus());
                    dispatchLog.setEndDate(new Date());
                    dispatchLog.setError("Auto-cleared on startup: run was in progress before server restart");
                    _dispatchLogLocalService.updateDispatchLog(dispatchLog);

                    _log.warn("Cleared stuck Graph run logId=" + dispatchLog.getDispatchLogId() +
                            " trigger='" + trigger.getName() + "' started " + dispatchLog.getStartDate());
                }
            }
        } catch (Exception e) {
            _log.error("Startup cleanup of stuck Graph runs failed", e);
        }
    }

    @Override
    public void doExecute(
            com.liferay.dispatch.model.DispatchTrigger dispatchTrigger,
            DispatchTaskExecutorOutput dispatchTaskExecutorOutput) throws Exception {

        // Cluster master check to execute only on master node
        if (!ClusterMasterExecutorUtil.isMaster()) {
            if (_log.isDebugEnabled()) {
                _log.debug("Skipping execution - not running on cluster master node");
            }
            return;
        }

        // Log start/finish at INFO so each run shows up in the logs
        long startMillis = System.currentTimeMillis();
        int messageCount = 0;
        _log.info(">>> Graph Scheduler started");

        // One HTTP client per run, used for token, delete and mark-as-read calls
        try (CloseableHttpClient httpClient = _httpClient()) {
            String tenantId = PropsUtil.get("graph.tenant.id");
            String clientId = PropsUtil.get("graph.client.id");
            String clientSecret = PropsUtil.get("graph.client.secret");
            String mailbox = PropsUtil.get("graph.mailbox");
            String mailboxEncoded = URLEncoder.encode(mailbox, StandardCharsets.UTF_8.name());

            if (_log.isDebugEnabled()) {
                _log.debug("Graph access token method begin");
            }

            String accessToken = getAuthToken(httpClient, tenantId, clientId, clientSecret);

            if (_log.isDebugEnabled()) {
                _log.debug("Graph access token obtained successfully");
            }

            Message[] messages = getMessagesFromGraph(accessToken, mailbox);

            if (messages == null || messages.length == 0) {
                if (_log.isDebugEnabled()) {
                    _log.debug("No messages in INBOX");
                }
                return;
            }

            messageCount = messages.length;

            // Only delete emails that were actually posted
            List<Message> delivered = new ArrayList<>();
            List<Message> notAccepted = new ArrayList<>();

            notifyMessageListeners(messages, delivered, notAccepted);

            deleteMessages(httpClient, accessToken, mailboxEncoded, delivered);

            // Emails no listener accepted (auto replies etc.) stay in the mailbox,
            // marked read so they aren't picked up again
            for (Message message : notAccepted) {
                markAsRead(httpClient, accessToken, mailboxEncoded, message);
            }

        } catch (Exception ex) {
            _log.error(">>>Graph Processing Error", ex);

            // Rethrow so the run shows as Failed in Job Scheduler
            throw ex;
        } finally {
            // Log finish for every run, including no messages and errors
            _log.info(">>> Graph Scheduler finished in " + (System.currentTimeMillis() - startMillis) +
                    " ms, messages=" + messageCount);
        }
    }

    private String getAuthToken(
            CloseableHttpClient client, String tenantId, String clientId, String clientSecret) throws Exception {
        String tokenUrl = "https://login.microsoftonline.com/" + tenantId + "/oauth2/v2.0/token";

        HttpPost post = new HttpPost(tokenUrl);

        String body = "client_id=" + URLEncoder.encode(clientId, "UTF-8") +
                "&scope=" + URLEncoder.encode("https://graph.microsoft.com/.default", "UTF-8") +
                "&client_secret=" + URLEncoder.encode(clientSecret, "UTF-8") +
                "&grant_type=client_credentials";

        post.setEntity(new StringEntity(body, StandardCharsets.UTF_8));
        post.setHeader("Content-Type", "application/x-www-form-urlencoded");

        // Response gets closed even if the call times out
        try (CloseableHttpResponse response = client.execute(post)) {

            String responseStr = IOUtils.toString(response.getEntity().getContent(), StandardCharsets.UTF_8);

            ObjectMapper mapper = new ObjectMapper();
            JsonNode tokenJson = mapper.readTree(responseStr);

            JsonNode tokenNode = tokenJson.get("access_token");
            if (tokenNode == null) {
                throw new IllegalStateException("Graph token request failed: " + responseStr);
            }

            return tokenNode.asText();
        }
    }

    private Message[] getMessagesFromGraph(String accessToken, String mailbox) throws Exception {

        String mailboxEncoded = URLEncoder.encode(mailbox, StandardCharsets.UTF_8.name());

        /**
         * Microsoft Graph API returns messages in JSON format with the following structure:
         * {
         *   "value": [
         *     {
         *       "id": "AAMk...",
         *       "subject": "Re: Discussion Thread",
         *       "from": { "emailAddress": { "name": "...", "address": "..." } },
         *       "toRecipients": [ { "emailAddress": { ... } } ],
         *       "body": { "contentType": "html", "content": "..." },
         *       "internetMessageHeaders": [ { "name": "In-Reply-To", "value": "..." }, ... ]
         *     }
         *   ]
         * }
         *
         * We parse this JSON and convert it to javax.mail.Message objects because:
         * 1. Liferay's existing MessageListener infrastructure expects javax.mail.Message objects
         * 2. Downstream hooks and listeners rely on standard email headers (In-Reply-To, References, Thread-Index)
         * 3. The internetMessageHeaders array contains critical threading information that identifies
         *    which discussion board thread the email reply belongs to (via mb_message.* format)
         * 4. This allows us to replace deprecated IMAP with Graph API without changing any downstream code
         */

        String unreadUrl = "https://graph.microsoft.com/v1.0/users/" + mailboxEncoded +
                "/mailFolders/Inbox/messages" +
                "?$filter=isRead%20eq%20false" +
                // Graph default page size is 10, read up to 50 per run.
                // Anything more gets picked up in the next run.
                "&$top=50" +
                "&$select=id,subject,from,toRecipients,ccRecipients,body,receivedDateTime," +
                "internetMessageId,conversationId,importance,hasAttachments,internetMessageHeaders";

        // _open() sets connect/read timeouts
        HttpURLConnection conn = _open(unreadUrl);
        String json;
        int status;

        try {
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", "Bearer " + accessToken);
            conn.setRequestProperty("Accept", "application/json");

            status = conn.getResponseCode();
            if (_log.isDebugEnabled()) {
                _log.debug("Graph read HTTP status: " + status);
            }

            InputStream is = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
            json = (is == null) ? "" : IOUtils.toString(is, StandardCharsets.UTF_8);
        } finally {
            // Release the connection even if the read times out
            conn.disconnect();
        }

        if (!(status >= 200 && status < 300)) {
            // Fail the run instead of returning silently
            throw new IOException("Graph read failed. HTTP " + status + " Response=" + json);
        }

        // Parse JSON response from Graph API

        ObjectMapper mapper = new ObjectMapper();
        JsonNode value = mapper.readTree(json).path("value");

        // Convert each Graph API message to javax.mail.Message format

        List<Message> messageList = new ArrayList<>();
        Properties props = new Properties();
        Session session = Session.getInstance(props);

        for (JsonNode graphMsg : value) {
            try {
                MimeMessage message = new MimeMessage(session);

                message.setSubject(graphMsg.path("subject").asText());

                String fromEmail = graphMsg.path("from").path("emailAddress").path("address").asText();
                String fromName = graphMsg.path("from").path("emailAddress").path("name").asText();
                message.setFrom(new InternetAddress(fromEmail, fromName));

                JsonNode toRecipients = graphMsg.path("toRecipients");
                for (JsonNode recipient : toRecipients) {
                    String email = recipient.path("emailAddress").path("address").asText();
                    String name = recipient.path("emailAddress").path("name").asText();
                    message.addRecipient(Message.RecipientType.TO, new InternetAddress(email, name));
                }

                String bodyContent = graphMsg.path("body").path("content").asText();
                String bodyType = graphMsg.path("body").path("contentType").asText();
                if ("html".equalsIgnoreCase(bodyType)) {
                    message.setContent(bodyContent, "text/html; charset=utf-8");
                } else {
                    message.setText(bodyContent, "utf-8");
                }

                String receivedDateTime = graphMsg.path("receivedDateTime").asText();
                if (receivedDateTime != null && !receivedDateTime.isEmpty()) {
                    try {
                        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'");
                        sdf.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                        message.setSentDate(sdf.parse(receivedDateTime));
                    } catch (Exception e) {
                        if (_log.isDebugEnabled()) {
                            _log.debug("Error parsing date", e);
                        }
                    }
                }

                String messageId = graphMsg.path("id").asText();
                message.setHeader("X-Graph-Message-Id", messageId);

                JsonNode headers = graphMsg.path("internetMessageHeaders");

                if (headers != null && headers.isArray()) {
                    for (JsonNode header : headers) {
                        String headerName = header.path("name").asText();
                        String headerValue = header.path("value").asText();

                        if (headerName != null && !headerName.isEmpty() &&
                            headerValue != null && !headerValue.isEmpty()) {

                            message.setHeader(headerName, headerValue);

                            if (_log.isDebugEnabled()) {
                                if ("In-Reply-To".equalsIgnoreCase(headerName) ||
                                    "References".equalsIgnoreCase(headerName) ||
                                    "Thread-Index".equalsIgnoreCase(headerName)) {
                                    _log.debug("CRITICAL HEADER - " + headerName + ": " + headerValue);
                                }
                            }
                        }
                    }
                } else {
                    if (_log.isDebugEnabled()) {
                        _log.debug("No internetMessageHeaders found for message: " + messageId);
                    }
                }

                message.saveChanges();
                messageList.add(message);

                if (_log.isDebugEnabled()) {
                    _log.debug("Converted message: " + message.getSubject());
                }

            } catch (Exception e) {
                _log.error("Error converting Graph message", e);
            }
        }

        return messageList.toArray(new Message[0]);
    }

    private void deleteMessages(
            CloseableHttpClient client, String accessToken, String mailboxEncoded, List<Message> messages) {

        for (Message message : messages) {
            String messageId = _graphMessageId(message);

            if (messageId == null) {
                continue;
            }

            boolean deleted = false;

            try {
                HttpDelete delete = new HttpDelete(
                        "https://graph.microsoft.com/v1.0/users/" + mailboxEncoded + "/messages/" + messageId);
                delete.setHeader("Authorization", "Bearer " + accessToken);

                // Response gets closed even if the call times out
                try (CloseableHttpResponse response = client.execute(delete)) {
                    int statusCode = response.getStatusLine().getStatusCode();

                    deleted = (statusCode == 204 || statusCode == 200 || statusCode == 404);

                    if (!deleted) {
                        _log.warn("Graph delete returned HTTP " + statusCode + " for messageId=" + messageId);
                    }
                }
            } catch (Exception e) {
                _log.error("Error deleting messageId=" + messageId, e);
            }

            // Delete failed - mark it read so the next run doesn't post it again
            if (!deleted) {
                markAsRead(client, accessToken, mailboxEncoded, message);
            }
        }
    }

    // Mark email as read. We only read unread emails, so it won't be picked up again.
    private void markAsRead(CloseableHttpClient client, String accessToken, String mailboxEncoded, Message message) {
        String messageId = _graphMessageId(message);

        if (messageId == null) {
            return;
        }

        try {
            HttpPatch patch = new HttpPatch(
                    "https://graph.microsoft.com/v1.0/users/" + mailboxEncoded + "/messages/" + messageId);
            patch.setHeader("Authorization", "Bearer " + accessToken);
            patch.setHeader("Content-Type", "application/json");
            patch.setEntity(new StringEntity("{\"isRead\":true}", StandardCharsets.UTF_8));

            try (CloseableHttpResponse response = client.execute(patch)) {
                int statusCode = response.getStatusLine().getStatusCode();

                if (statusCode < 200 || statusCode >= 300) {
                    _log.error("Graph mark-as-read returned HTTP " + statusCode + " for messageId=" + messageId +
                            "; it may be processed again on the next run");
                }
            }
        } catch (Exception e) {
            _log.error("Error marking messageId=" + messageId + " as read; it may be processed again on the next run", e);
        }
    }

    private static String _graphMessageId(Message message) {
        try {
            String[] ids = message.getHeader("X-Graph-Message-Id");

            return (ids == null || ids.length == 0) ? null : ids[0];
        } catch (MessagingException e) {
            return null;
        }
    }

    /**
     * Post each email separately:
     * - posted               -> delivered (deleted after)
     * - no listener accepted -> notAccepted (kept in mailbox, marked read)
     * - exception on posting -> left unread, retried in next run
     * One bad email doesn't stop the rest.
     */
    protected void notifyMessageListeners(
            Message[] messages, List<Message> delivered, List<Message> notAccepted) {

        if (_log.isDebugEnabled()) {
            _log.debug("messages length >> " + messages.length);
        }

        for (Message emailMessage : messages) {
            String from = null;
            String subject = null;

            try {
                from = getEmailAddress(emailMessage.getFrom());
                subject = emailMessage.getSubject();
                String recipient = getEmailAddress(emailMessage.getRecipients(Message.RecipientType.TO));

                List<String> recipients = new ArrayList<>();
                recipients.add(recipient);

                if (_log.isDebugEnabled()) {
                    _log.debug("From >> " + from);
                    _log.debug("Recipient >> " + recipient);
                }

                boolean accepted = false;

                for (MessageListener messageListener : _messageListenerWrappers.values()) {
                    if (messageListener.accept(from, recipients, emailMessage)) {
                        messageListener.deliver(from, recipients, emailMessage);
                        accepted = true;
                    }
                }

                if (accepted) {
                    delivered.add(emailMessage);
                } else {
                    notAccepted.add(emailMessage);
                    _log.warn("No listener accepted email from=" + from + " subject='" + subject +
                            "'; kept in mailbox and marked read");
                }
            } catch (Exception e) {
                _log.error("Failed to post email from=" + from + " subject='" + subject +
                        "'; left unread in mailbox, will retry on next run", e);
            }
        }
    }

    protected String getEmailAddress(javax.mail.Address[] addresses) {
        if (addresses == null || addresses.length == 0) {
            return "";
        }

        javax.mail.internet.InternetAddress internetAddress =
                (javax.mail.internet.InternetAddress) addresses[0];

        return internetAddress.getAddress();
    }

    // HttpURLConnection with connect/read timeouts, used for reading messages
    private static HttpURLConnection _open(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(_connectTimeout());
        conn.setReadTimeout(_readTimeout());
        return conn;
    }

    // HttpClient with connect/read timeouts, created once per run
    private static CloseableHttpClient _httpClient() {
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(_connectTimeout())
                .setConnectionRequestTimeout(_connectTimeout())
                .setSocketTimeout(_readTimeout())
                .build();

        return HttpClients.custom().setDefaultRequestConfig(requestConfig).build();
    }

    // Timeouts are read from portal-ext.properties
    private static int _connectTimeout() {
        return _requiredTimeout("graph.connect.timeout.ms");
    }

    private static int _readTimeout() {
        return _requiredTimeout("graph.read.timeout.ms");
    }

    // Missing or 0 would mean no timeout, so fail the run with a clear error instead
    private static int _requiredTimeout(String key) {
        int value = GetterUtil.getInteger(PropsUtil.get(key));

        if (value <= 0) {
            throw new IllegalStateException(
                    "Missing or invalid '" + key + "' in portal-ext.properties; Graph call not made");
        }

        return value;
    }

    @Reference(
            cardinality = ReferenceCardinality.MULTIPLE,
            policy = ReferencePolicy.DYNAMIC,
            policyOption = ReferencePolicyOption.GREEDY,
            service = MessageListener.class
    )
    protected void addMessageListener(final MessageListener messageListener) {
        MessageListenerWrapper messageListenerWrapper = new MessageListenerWrapper(messageListener);
        _messageListenerWrappers.put(messageListener, messageListenerWrapper);
    }

    protected void removeMessageListener(final MessageListener messageListener) {
        _messageListenerWrappers.remove(messageListener);
    }

    private final Map<MessageListener, MessageListenerWrapper> _messageListenerWrappers =
            new ConcurrentHashMap<>();

    // Used by the startup cleanup in activate()
    @Reference
    private DispatchLogLocalService _dispatchLogLocalService;

    @Reference
    private DispatchTriggerLocalService _dispatchTriggerLocalService;

    @Override
    public String getName() {
        return "Custom Discussion Graph Notifications";
    }
}
