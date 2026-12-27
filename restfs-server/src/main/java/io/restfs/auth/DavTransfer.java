package io.restfs.auth;

import java.io.IOException;

@FunctionalInterface
interface DavTransfer {
    DavTransfer SAME_SPACE = DavFiles::write;
    DavTransfer CROSS_SPACE = (files, user, target) -> { throw new WebDavServlet.Failure(403); };

    void execute(DavFiles files, WebDavServlet.User user, DavPath target) throws IOException;
}
