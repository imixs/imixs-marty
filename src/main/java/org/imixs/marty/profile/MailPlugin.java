/*******************************************************************************
 *  Imixs Workflow 
 *  Copyright (C) 2001, 2011 Imixs Software Solutions GmbH,  
 *  http://www.imixs.com
 *  
 *  This program is free software; you can redistribute it and/or 
 *  modify it under the terms of the GNU General Public License 
 *  as published by the Free Software Foundation; either version 2 
 *  of the License, or (at your option) any later version.
 *  
 *  This program is distributed in the hope that it will be useful, 
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of 
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU 
 *  General Public License for more details.
 *  
 *  You can receive a copy of the GNU General Public
 *  License at http://www.gnu.org/licenses/gpl.html
 *  
 *  Project: 
 *  	http://www.imixs.org
 *  	http://java.net/projects/imixs-workflow
 *  
 *  Contributors:  
 *  	Imixs Software Solutions GmbH - initial API and implementation
 *  	Ralph Soika - Software Developer
 *******************************************************************************/

package org.imixs.marty.profile;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.naming.NamingException;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.imixs.workflow.FileData;
import org.imixs.workflow.ItemCollection;
import org.imixs.workflow.engine.DocumentService;
import org.imixs.workflow.exceptions.PluginException;
import org.imixs.workflow.exceptions.QueryException;
import org.imixs.workflow.util.XMLParser;

import jakarta.activation.DataHandler;
import jakarta.activation.DataSource;
import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.ByteArrayDataSource;

/**
 * This Plugin extends the Imixs Workflow MailPlugin.
 * <p>
 * The Plugin translates recipient addresses with the mail address stored in the
 * users profile.
 * <p>
 * The Plugin also supports the environment variable 'mail.authenticatedSender'
 * that can be used to send out mails with a from address in the format:
 * "COMPANY - {username} <webmaster@info.com>"
 * <p>
 * In addition this plugin adds the attachments from a snapshot workItem into
 * the mail body if the tag <attachment/> was found. A attachment can be named:
 * <p>
 * 
 * <pre>
 * {@code
 *     <attachments>order.pdf</attachments>
 *  
 *  <attachments><itemvalue>_ordernumber</itemvalue>.pdf</attachments>
 * 
 * }
 * </pre>
 * 
 * <p>
 * An Attachment can also be taken from a textblock. *
 * 
 * <pre>
 * {@code
 *  
 *     <attachments textblock="my_block"></attachments>
 * }
 * </pre>
 * 
 * @author rsoika
 * @version 2.0
 */
public class MailPlugin extends org.imixs.workflow.engine.plugins.MailPlugin {

    public static final String SNAPSHOTID = "$snapshotid";
    public static final String PROFILESERVICE_NOT_BOUND = "PROFILESERVICE_NOT_BOUND";
    public static final String PROPERTYSERVICE_NOT_BOUND = "PROPERTYSERVICE_NOT_BOUND";
    public static final String INVALID_EMAIL = "INVALID_EMAIL";
    public static final String ERROR_MESSAGE_SIZE = "ERROR_MESSAGE_SIZE";
    public static final String ERROR_MAIL_BODY = "ERROR_MAIL_BODY";
    public static final String ERROR_ATTACH_FILES = "ERROR_ATTACH_FILES";
    public static final String ITEM_INVALID_RECIPIENTS = "mail.invalidrecipients";

    // Recipients skipped because of an invalid or unresolvable address
    private List<String> invalidRecipients = new ArrayList<>();
    // true if recipients (TO) were defined but none of them was valid
    private boolean allRecipientsInvalid = false;

    // Max size of the encoded mail message in bytes (default 25 MB - matches
    // typical relay limit)
    @Inject
    @ConfigProperty(name = "mail.maxMessageSize", defaultValue = "26214400")
    long mailMaxMessageSize;

    // Sum of the raw (unencoded) attachment bytes of the current mail
    private long attachmentBytes = 0;

    private static Logger logger = Logger.getLogger(MailPlugin.class.getName());

    @Inject
    @ConfigProperty(name = "mail.authenticatedSender")
    Optional<String> mailAuthenticatedSender;

    @Inject
    ProfileService profileService;

    @Inject
    DocumentService documentService;

    /**
     * This method adds the attachments of a workitem to the MimeMessage.
     * <p>
     * Errors that would lead to an invalid or incomplete mail message (unreadable
     * body, failed attachments, message size exceeded) are reported as a
     * PluginException so that the processing is canceled before the mail is sent.
     */
    @Override
    public ItemCollection run(ItemCollection workitem, ItemCollection event) throws PluginException {
        // reset attachment counter for this mail
        attachmentBytes = 0;
        invalidRecipients.clear();
        // true if recipients (TO) were defined but none of them was valid.
        // NOTE: This flag is set as a side effect of the overridden method
        // getRecipients(), which is called by super.run(). It must be evaluated
        // in run() after super.run() returned.
        allRecipientsInvalid = false;

        // run default functionality
        ItemCollection result = super.run(workitem, event);

        // no valid TO recipient left - the parent plugin silently canceled the mail
        if (allRecipientsInvalid) {
            throw new PluginException(MailPlugin.class.getSimpleName(), INVALID_EMAIL,
                    "Mail can not be sent - no valid recipient address found: "
                            + String.join(", ", invalidRecipients));
        }
        // document skipped recipients in the workitem (empty list if all were valid)
        workitem.setItemValue(ITEM_INVALID_RECIPIENTS, new ArrayList<>(invalidRecipients));

        // now get the Mail Session object
        MimeMessage mailMessage = (MimeMessage) super.getMailMessage();
        if (mailMessage == null) {
            return result;
        }

        try {
            if (mailAuthenticatedSender.isPresent()) {
                sendFromAuthenticatedSender(workitem, event, mailMessage);
            }

            // read the message body created by the parent plugin
            String content = null;
            MimeBodyPart messagePart = null;
            Multipart multipart = super.getMultipart();
            try {
                messagePart = (MimeBodyPart) multipart.getBodyPart(0);
                content = (String) messagePart.getContent();
            } catch (MessagingException | ArrayIndexOutOfBoundsException | IOException | ClassCastException e) {
                throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_MAIL_BODY,
                        "Unable to read mail body: " + e.getMessage(), e);
            }

            // did our message body contain a <attachments .....?
            if (content != null && content.toLowerCase().indexOf("<attachments") != -1) {
                try {
                    content = attachFiles(workitem, content);
                } catch (MessagingException e) {
                    throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_ATTACH_FILES,
                            "Unable to attach files to mail message: " + e.getMessage(), e);
                }
                // update mail body (attachment tags are removed now)
                messagePart.setContent(content, this.getContentType());

                // verify the estimated message size before the mail is sent in close()
                validateMessageSize(content);
            }
        } catch (MessagingException | UnsupportedEncodingException e) {
            throw new PluginException(MailPlugin.class.getSimpleName(),
                    ERROR_MAIL_MESSAGE, e.getMessage(), e);
        }
        return result;
    }

    /**
     * This helper method builds a from address in the format
     * "COMPANY - {username} <webmaster@info.com>"
     * and sets the sender to the given mail address.
     * This ensures that the mail is not rejected by DKIM, SPF, DMARC rules.
     * <p>
     * The replyTo address is validated. If it is invalid (e.g. contains umlauts)
     * the sender address is used as fallback.
     */
    private void sendFromAuthenticatedSender(ItemCollection workitem, ItemCollection event, MimeMessage mailMessage)
            throws MessagingException, UnsupportedEncodingException {
        logger.info("├── 📭 set authenticated sender...");
        InternetAddress adr = getInternetAddress(getFrom(workitem, event));
        String mailDefaultPattern = mailAuthenticatedSender.get();
        String sender = mailDefaultPattern;
        String sReplyTo = null;

        // Expected format "COMPANY - {username} <webmaster@info.com>"
        int start = mailDefaultPattern.lastIndexOf('<');
        int end = mailDefaultPattern.lastIndexOf('>');
        if (start >= 0 && end >= 0) {
            String senderDisplayName = mailDefaultPattern.substring(0, start);
            sender = mailDefaultPattern.substring(start + 1, end);

            // create custom from...
            String userName = this.getWorkflowService().getUserName();
            ItemCollection profile = profileService.findProfileById(userName);
            if (profile != null) {
                sReplyTo = profile.getItemValueString("txtemail");
                senderDisplayName = senderDisplayName.replace("{username}",
                        profile.getItemValueString("txtuserName"));
            } else {
                logger.warning("├── ⚠️ no matching user profile found for " + userName + " - switch to default");
            }
            InternetAddress fromAddress = new InternetAddress(sender, senderDisplayName);
            mailMessage.setFrom(fromAddress);
            logger.info("│  ├── from:" + fromAddress.getPersonal() + "<" + fromAddress.getAddress() + ">");
        }

        logger.info("│  ├── sender='" + sender + "'");
        mailMessage.setHeader("Sender", sender);

        // compute replyTo: profile -> mail.replyTo -> from address -> sender
        if (sReplyTo == null || sReplyTo.isBlank()) {
            sReplyTo = getReplyTo(workitem, event);
        }
        if ((sReplyTo == null || sReplyTo.isBlank()) && adr != null) {
            sReplyTo = adr.getAddress();
        }
        String validReplyTo = resolveValidAddress(sReplyTo);
        if (validReplyTo == null) {
            logger.warning("├── ⚠️ invalid replyTo address '" + sReplyTo + "' - using sender address");
            validReplyTo = sender;
        }
        logger.info("│  ├── replyTo:" + validReplyTo);
        mailMessage.setReplyTo(new InternetAddress[] { new InternetAddress(validReplyTo) });
    }

    /**
     * Returns only valid TO recipients. Invalid addresses are collected in the
     * list 'invalidRecipients'. If recipients were defined but none of them is
     * valid, the flag 'allRecipientsInvalid' is set.
     */
    @Override
    public List<String> getRecipients(ItemCollection documentContext, ItemCollection documentActivity) {
        int invalidCountBefore = invalidRecipients.size();
        List<String> validRecipients = filterValidRecipients(
                super.getRecipients(documentContext, documentActivity));
        allRecipientsInvalid = validRecipients.isEmpty() && invalidRecipients.size() > invalidCountBefore;
        return validRecipients;
    }

    @Override
    public List<String> getRecipientsCC(ItemCollection documentContext, ItemCollection documentActivity) {
        return filterValidRecipients(super.getRecipientsCC(documentContext, documentActivity));
    }

    @Override
    public List<String> getRecipientsBCC(ItemCollection documentContext, ItemCollection documentActivity) {
        return filterValidRecipients(super.getRecipientsBCC(documentContext, documentActivity));
    }

    /**
     * this helper method creates an internet address from a string if the string
     * has illegal characters like whitespace the string will be surrounded with "".
     * If you subclass this MailPlugin Class you can overwrite this method to return
     * a different mail-address name or lookup a mail attribute in a directory like
     * a ldap directory.
     * 
     * @param aAddr
     * @return
     * @throws AddressException
     */
    @Override
    public InternetAddress getInternetAddress(String aAddr) throws AddressException {

        // is smtp address skip profile lookup?
        if (aAddr.indexOf('@') > -1)
            return super.getInternetAddress(aAddr);

        // try to get email from the users profile
        try {
            aAddr = fetchEmail(aAddr);
            if (aAddr.indexOf('@') == -1) {
                logger.warning("smtp mail address for '" + aAddr + "' could not be resolved!");
                return null;
            }
        } catch (NamingException e) {
            // no valid email was found!
            logger.warning("smtp mail address for '" + aAddr + "' could not be resolved - " + e.getMessage());
            // e.printStackTrace();
            // avoid sending mail to this address!
            return null;
        }
        return super.getInternetAddress(aAddr);
    }

    /**
     * This method lookups the emailadress for a given user account through the
     * ProfileService. If no profile is found or email is not valid the method
     * throws a NamingException.
     * 
     * @param aUserID
     * @return
     * @throws NamingException
     */
    private String fetchEmail(String aUserID) throws NamingException {

        ItemCollection itemColProfile = profileService.findProfileById(aUserID);

        if (itemColProfile == null)
            throw new NamingException("No Profile found for: " + aUserID);

        String sEmail = itemColProfile.getItemValueString("txtEmail");

        logger.fine("ProfileService - EmailLookup =" + sEmail);

        if (sEmail != null && !"".equals(sEmail)) {
            if (sEmail.indexOf("http") > -1 || sEmail.indexOf("//") > -1)
                throw new NamingException("Invalid Email: ID=" + aUserID + " Email=" + sEmail);
            return sEmail;
        }

        // test if account contains protokoll information - this
        if (aUserID.indexOf("http") > -1 || aUserID.indexOf("//") > -1)
            throw new NamingException("Invalid Email: ID=" + aUserID);

        return aUserID;
    }

    /**
     * This method adds all files defined in the mail body with the
     * {@code <attachments>} tag. The files are looked up either in the workitem
     * or in a textblock.
     * <p>
     * The tag value is interpreted as a regular expression. If no file matches
     * the pattern, no file is attached. This is not an error.
     * <p>
     * If a matching file is found but its content cannot be resolved (neither
     * in the workitem nor in the snapshot), a PluginException is thrown, because
     * sending the mail with an empty attachment makes no sense.
     *
     * @param workitem - the current workitem
     * @param content  - the mail body containing the attachments tags
     * @return the new content with all attachments tags removed
     * @throws MessagingException if a mime part can not be created
     * @throws PluginException    if a matching file has no content or the file
     *                            pattern is invalid
     */
    private String attachFiles(ItemCollection workitem, String content)
            throws MessagingException, PluginException {
        logger.finest("......attaching files");

        if (content == null || content.isEmpty()) {
            return content;
        }

        // get all attachment tags.
        List<String> tags = XMLParser.findTags(content, "attachments");

        for (String _tag : tags) {
            ItemCollection attachmentContext = null;
            logger.finest("......attachments tag=" + _tag);

            // check if the tag contains a textblock attribute.
            if (_tag.contains("textblock")) {
                String textblockName = XMLParser.findAttribute(_tag, "textblock");
                logger.finest("......attaching textblock " + textblockName);
                // <attachments textblock="my_block" />
                if (textblockName == null || textblockName.isEmpty()) {
                    logger.warning("wrong or empty attribute 'textblock' in tag " + _tag + " - please verify model!");
                    // remove the tag
                    content = content.replace(_tag, "");
                    continue;
                }
                ItemCollection textBlockDocument = loadTextBlock(textblockName);
                if (textBlockDocument == null) {
                    logger.warning("textblock '" + textblockName + "' is not defined!");
                    // remove the tag
                    content = content.replace(_tag, "");
                    continue;
                }
                if (!"FILE".equals(textBlockDocument.getItemValueString("txtmode"))) {
                    logger.warning("textblock '" + textblockName + "' is not defined as type FILE!");
                    // remove the tag
                    content = content.replace(_tag, "");
                    continue;
                }
                attachmentContext = textBlockDocument;
            } else {
                // default
                attachmentContext = workitem;
            }

            // fetch the snapshot for the current attachmentContext
            ItemCollection snapshotWorkitem = this.getWorkflowService().getDocumentService()
                    .load(attachmentContext.getItemValueString(SNAPSHOTID));

            // get the value of attachments
            String sFilePattern = XMLParser.findTagValue(_tag, "attachments");
            sFilePattern = sFilePattern.trim();
            logger.finest("......MailPlugin attach file pattern: \"" + sFilePattern + "\"");

            // build a regex pattern if a pattern exists....
            Pattern pattern = null;
            if (!sFilePattern.isEmpty()) {
                try {
                    pattern = Pattern.compile(sFilePattern);
                } catch (PatternSyntaxException e) {
                    throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_ATTACH_FILES,
                            "Invalid file pattern '" + sFilePattern + "' in attachments tag - please verify model!", e);
                }
            }

            // iterate over all files ....
            List<String> fileNames = attachmentContext.getFileNames();
            logger.finest("......total count of file=" + fileNames.size());
            for (String aFileName : fileNames) {
                // skip files not matching the pattern (no match is not an error)
                if (pattern != null && !pattern.matcher(aFileName).find()) {
                    continue;
                }

                // fetch the file
                FileData fileData = attachmentContext.getFileData(aFileName);
                if (fileData == null) {
                    continue;
                }
                // the content of the file might be stored in the snapshot only
                if (fileData.getContent() == null || fileData.getContent().length < 4) {
                    logger.finest("......file found, but we need a snapshot....");
                    if (snapshotWorkitem == null) {
                        throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_ATTACH_FILES,
                                "Unable to attach file '" + aFileName + "': snapshot is missing!");
                    }
                    fileData = snapshotWorkitem.getFileData(aFileName);
                    if (fileData == null || fileData.getContent() == null || fileData.getContent().length < 4) {
                        throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_ATTACH_FILES,
                                "Unable to attach file '" + aFileName + "': no content found in snapshot!");
                    }
                }

                logger.finest("......MailPlugin - attach : " + aFileName);
                // now attach the file
                Multipart multipart = super.getMultipart();
                MimeBodyPart attachmentPart = new MimeBodyPart();
                // construct the body part from the byte array
                DataSource dataSource = new ByteArrayDataSource(fileData.getContent(),
                        fileData.getContentType());
                attachmentPart.setDataHandler(new DataHandler(dataSource));
                attachmentPart.setFileName(aFileName);
                attachmentPart.setDescription("");
                // count raw attachment size for the message size validation
                attachmentBytes += fileData.getContent().length;
                multipart.addBodyPart(attachmentPart);
            }

            // remove the tag
            content = content.replace(_tag, "");
        }

        return content;
    }

    /**
     * Helper method to load a text-block workitem
     * 
     * @see Imixs-Office-Workflow
     * 
     * @param name
     * @return
     */
    public ItemCollection loadTextBlock(String name) {
        ItemCollection textBlockItemCollection = null;
        // check cache...

        // try to load by ID....
        textBlockItemCollection = documentService.load(name);
        if (textBlockItemCollection == null) {
            // not found by ID so lets try to load it by txtname.....
            // load text-block....
            String sQuery = "(type:\"" + "textblock" + "\" AND txtname:\"" + name + "\")";
            Collection<ItemCollection> col;
            try {
                col = documentService.find(sQuery, 1, 0);

                if (col.size() > 0) {
                    textBlockItemCollection = col.iterator().next();
                } else {
                    logger.warning("Missing text-block : '" + name + "'");
                }
            } catch (QueryException e) {
                logger.warning("getTextBlock - invalid query: " + e.getMessage());
            }

        }

        return textBlockItemCollection;
    }

    /**
     * Estimates the final size of the encoded mail message and throws a
     * PluginException if it exceeds the configured limit 'mail.maxMessageSize'.
     * <p>
     * Attachments are base64 encoded which increases their size by 4/3 plus a
     * CRLF line break every 76 characters. A fixed reserve is added for headers
     * and MIME boundaries.
     *
     * @param body - the mail body content
     * @throws PluginException if the estimated size exceeds the limit
     */
    private void validateMessageSize(String body) throws PluginException {
        long encodedAttachments = (long) Math.ceil(attachmentBytes * 4.0 / 3.0 * 78.0 / 76.0);
        long bodySize = body != null ? body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length : 0;
        long estimatedSize = encodedAttachments + bodySize + 16 * 1024;

        logger.info("│  ├── estimated message size: " + (estimatedSize / 1024) + " KB");
        if (estimatedSize > mailMaxMessageSize) {
            throw new PluginException(MailPlugin.class.getSimpleName(), ERROR_MESSAGE_SIZE,
                    "Mail message too large: ~" + (estimatedSize / (1024 * 1024)) + " MB (limit: "
                            + (mailMaxMessageSize / (1024 * 1024)) + " MB). Please reduce the attachments.");
        }
    }

    /**
     * Filters a list of recipients (user ids or smtp addresses) and returns the
     * resolved smtp addresses of all valid recipients. Invalid recipients are
     * logged and added to the list 'invalidRecipients'.
     */
    private List<String> filterValidRecipients(List<String> recipients) {
        List<String> result = new ArrayList<>();
        if (recipients == null) {
            return result;
        }
        for (String recipient : recipients) {
            if (recipient == null || recipient.isBlank()) {
                continue;
            }
            String email = resolveValidAddress(recipient);
            if (email != null) {
                result.add(email);
            } else {
                logger.warning("├── ⚠️ invalid mail address '" + recipient + "' - recipient skipped!");
                invalidRecipients.add(recipient);
            }
        }
        return result;
    }

    /**
     * Resolves a recipient (user id or smtp address) into a valid smtp address.
     * Returns null if the address can not be resolved, is syntactically invalid
     * or contains non-ASCII characters (e.g. German umlauts). Non-ASCII addresses
     * are rejected because the mail relay does not support SMTPUTF8.
     */
    private String resolveValidAddress(String recipient) {
        if (recipient == null || recipient.isBlank()) {
            return null;
        }
        try {
            InternetAddress address = getInternetAddress(recipient);
            if (address == null) {
                return null;
            }
            address.validate();
            String email = address.getAddress();
            if (email == null || !StandardCharsets.US_ASCII.newEncoder().canEncode(email)) {
                return null;
            }
            return email;
        } catch (AddressException e) {
            return null;
        }
    }
}
