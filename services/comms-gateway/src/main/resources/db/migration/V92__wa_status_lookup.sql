SET lock_timeout = '5s';
-- COM-015: Meta's status webhook names the WhatsApp message id, not the clinic. The status drain finds the row with
-- app.wa_status_lookup = 'on' (set_config(..., true), SELECT only, WhatsAppStatusService.drain is the one caller), then binds
-- that clinic for the update, like the SMS delivery reports (V26 dlr_lookup).
-- shortcut: a GUC like phone_routes.route_lookup instead of a SECURITY DEFINER owner role.
CREATE POLICY wa_status_lookup ON outbound_messages FOR SELECT
  USING (channel = 'whatsapp' AND current_setting('app.wa_status_lookup', true) = 'on');
