CREATE UNIQUE INDEX profile__dingtalk_identity__idx
    ON profile ((props->>'~:dingtalk/client-id'), (props->>'~:dingtalk/open-id'))
 WHERE auth_backend = 'dingtalk'
   AND deleted_at IS NULL
   AND props->>'~:dingtalk/client-id' IS NOT NULL
   AND props->>'~:dingtalk/open-id' IS NOT NULL;
