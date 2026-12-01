package org.apache.jackrabbit.core.version;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import javax.jcr.RepositoryException;

import org.apache.commons.io.IOUtils;
import org.apache.jackrabbit.core.fs.FileSystem;
import org.apache.jackrabbit.core.fs.FileSystemException;
import org.apache.jackrabbit.core.fs.FileSystemResource;

/**
 * The record of the removal of the version storage, in the file system of the repository. The
 * record lies outside the tables of the version storage, so a removal that stops half way keeps
 * it. With the Jahia configuration, that file system is a database file system that every cluster
 * node shares.
 */
final class VersionStorageRemovalRecord {

    /**
     * The state of the removal.
     */
    enum State {
        /**
         * No removal started.
         */
        NONE,
        /**
         * A removal started, and did not end. The version storage can keep some rows.
         */
        STARTED,
        /**
         * A removal emptied the version storage.
         */
        COMPLETED
    }

    /**
     * The path of the record, next to the <code>/meta/rootUUID</code> file of the repository.
     */
    static final String PATH = "/meta/versionStorageRemoval";

    private final FileSystemResource resource;

    VersionStorageRemovalRecord(FileSystem repositoryFileSystem) {
        this.resource = new FileSystemResource(repositoryFileSystem, PATH);
    }

    /**
     * Reads the state of the removal.
     *
     * @return the recorded state, or {@link State#NONE} with no record
     * @throws RepositoryException if the record cannot be read, or holds an unknown state
     */
    State read() throws RepositoryException {
        try {
            if (!resource.exists()) {
                return State.NONE;
            }
            InputStream in = resource.getInputStream();
            try {
                String value = IOUtils.toString(in, StandardCharsets.US_ASCII).trim();
                return State.valueOf(value);
            } finally {
                IOUtils.closeQuietly(in);
            }
        } catch (FileSystemException | IOException | IllegalArgumentException e) {
            throw new RepositoryException("Unable to read the record of the removal of the version storage: " + PATH, e);
        }
    }

    /**
     * Removes the record, when a removal changed nothing.
     *
     * @throws RepositoryException if the record cannot be removed
     */
    void clear() throws RepositoryException {
        try {
            if (resource.exists()) {
                resource.delete();
            }
        } catch (FileSystemException e) {
            throw new RepositoryException("Unable to remove the record of the removal of the version storage: " + PATH, e);
        }
    }

    /**
     * Writes the state of the removal.
     *
     * @param state {@link State#STARTED} or {@link State#COMPLETED}
     * @throws RepositoryException if the record cannot be written
     */
    void write(State state) throws RepositoryException {
        try {
            resource.makeParentDirs();
            OutputStream out = resource.getOutputStream();
            try {
                out.write(state.name().getBytes(StandardCharsets.US_ASCII));
            } finally {
                out.close();
            }
        } catch (FileSystemException | IOException e) {
            throw new RepositoryException("Unable to write the record of the removal of the version storage: " + PATH, e);
        }
    }
}
